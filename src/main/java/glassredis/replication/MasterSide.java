package glassredis.replication;

import glassredis.command.Client;
import glassredis.command.Errors;
import glassredis.command.Numbers;
import glassredis.observe.ReplicationSnapshot;
import glassredis.persistence.RdbLoader;
import glassredis.persistence.RdbWriter;
import glassredis.resp.RespValue;
import glassredis.store.Keyspace;

import java.io.IOException;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static glassredis.replication.Wire.ascii;
import static glassredis.replication.Wire.command;
import static glassredis.replication.Wire.log;
import static glassredis.replication.Wire.text;

/**
 * 마스터 역할 - 이 서버에 붙은 레플리카들 (replication.c 의 MASTER 부분)
 * 체인 중간 레플리카도 하위 레플리카에겐 이 역할
 * 실행 스레드 전용 - 소켓 쓰기만 레플리카별 쓰기 스레드
 *
 * <pre>
 *   쓰기 명령 ─▶ feed() ─▶ 공유 버퍼 블록 ─▶ beforeSleep 에 레플리카별로 넘김 ─▶ 쓰기 스레드 ─▶ 소켓
 *                              │
 *                              └─ 백로그 (repl-backlog-size) - 끊겼다 돌아온 레플리카의 PSYNC 용
 * </pre>
 */
final class MasterSide {

    private static final byte[] NEWLINE = {'\n'};

    private final Replicator.Config config;
    private final Keyspace keyspace;
    private final Replicator.Children children;
    /** 실행 스레드 큐 - 쓰기 스레드 콜백을 실행 스레드로 */
    private final Consumer<Runnable> executor;
    /** server.unixtime */
    private final LongSupplier clock;
    private final ReplicationIds ids;
    /** server.masterhost != NULL - 레플리카 쪽 상태 */
    private final BooleanSupplier following;
    /** rdbPopulateSaveInfo - 디스크리스 RDB 에 실을 복제 정보 */
    private final Supplier<RdbWriter.ReplInfo> saveInfo;

    /** server.slaves */
    private final List<ReplicaLink> slaves = new ArrayList<>();
    private final ReplicationBuffer buffer;
    private final ReplicationEvents events;

    /** server.slaveseldb - -1 이면 다음 명령 앞에 SELECT */
    private int slaveseldb = -1;
    /** server.repl_no_slaves_since */
    private long noSlavesSince;
    /** replication_cron_loops */
    private long cronLoops;

    /** 디스크리스 전송 - child_type RDB + rdb_child_type SOCKET, 없으면 null */
    private CompletableFuture<Void> socketTransfer;
    /** 디스크리스 직렬화 결과 - 실패면 자식 비정상 종료 */
    private CompletableFuture<byte[]> socketPayload;
    /** 디스크리스 대상 레플리카별 전송 결과 */
    private Map<ReplicaLink, CompletableFuture<Void>> socketTransfers = Map.of();

    private long statSyncFull;
    private long statSyncPartialOk;
    private long statSyncPartialErr;

    /** 디스크리스 RDB 의 EOF·CRC64 계산 - fork 된 자식 역할 */
    private final ExecutorService rdbThread = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("glass-redis-repl-rdb").daemon(true).factory());

    MasterSide(Replicator.Config config, Keyspace keyspace, Replicator.Children children,
               Consumer<Runnable> executor, LongSupplier clock, ReplicationIds ids,
               BooleanSupplier following, Supplier<RdbWriter.ReplInfo> saveInfo) {
        this.config = config;
        this.keyspace = keyspace;
        this.children = children;
        this.executor = executor;
        this.clock = clock;
        this.ids = ids;
        this.following = following;
        this.saveInfo = saveInfo;
        this.buffer = new ReplicationBuffer(config.backlogSize(), slaves, this::checkOutputBufferLimit);
        this.events = new ReplicationEvents(buffer::masterReplOffset);
        this.noSlavesSince = clock.getAsLong();
    }

    ReplicationBuffer buffer() {
        return buffer;
    }

    ReplicationEvents events() {
        return events;
    }

    /** 스트림이 선택한 DB - 아직 없으면 0 */
    int streamDb() {
        return slaveseldb == -1 ? 0 : slaveseldb;
    }

    boolean hasSlaves() {
        return !slaves.isEmpty();
    }

    int replicaCount() {
        return slaves.size();
    }

    long syncFull() {
        return statSyncFull;
    }

    long syncPartialOk() {
        return statSyncPartialOk;
    }

    long syncPartialErr() {
        return statSyncPartialErr;
    }

    /** 디스크리스 전송 중 - hasActiveChildProcess 에 포함 */
    boolean socketChildActive() {
        return socketTransfer != null;
    }

    /**
     * finishShutdown 의 killRDBChild (소켓 대상) - 진행 중 디스크리스 전송 중단
     * 받던 레플리카는 끊음 - 자식이 신호로 끝난 뒤 updateSlavesWaitingBgsave(C_ERR) 와 같은 결과
     */
    void killSocketTransfer() {
        if (socketTransfer == null) {
            return;
        }
        log("There is a child saving an .rdb. Killing it!");
        Map<ReplicaLink, CompletableFuture<Void>> transfers = socketTransfers;
        socketTransfer = null;
        socketPayload = null;
        socketTransfers = Map.of();
        for (ReplicaLink slave : transfers.keySet()) {
            if (slave.state == ReplicaLink.State.WAIT_BGSAVE_END) {
                free(slave, "diskless transfer aborted, shutdown");
            }
        }
    }

    /** isReadyToShutdown - 모든 레플리카가 지금 오프셋까지 ACK (레플리카 없으면 바로) */
    boolean readyToShutdown() {
        long offset = buffer.masterReplOffset();
        for (ReplicaLink slave : slaves) {
            if (slave.ackOffset != offset) {
                return false;
            }
        }
        return true;
    }

    /** finishShutdown 앞부분 - 뒤처진 레플리카와 동기화된 수 기록 */
    void logReplicasAtShutdown() {
        long offset = buffer.masterReplOffset();
        long now = clock.getAsLong();
        int lagging = 0;
        for (ReplicaLink slave : slaves) {
            if (slave.ackOffset != offset) {
                lagging++;
                long lag = slave.state == ReplicaLink.State.ONLINE ? now - slave.ackTime : 0;
                log("Lagging replica %s reported offset %d behind master, lag=%d, state=%s.",
                        slave.name(), offset - slave.ackOffset, lag, stateName(slave));
            }
        }
        if (!slaves.isEmpty()) {
            log("%d of %d replicas are in sync when shutting down.", slaves.size() - lagging, slaves.size());
        }
    }

    /**
     * replicationFeedSlaves - 명령 하나를 RESP 배열로 스트림에 추가
     * 레플리카 여부 판단은 호출한 쪽 (레플리카는 마스터 스트림 원본을 중계)
     *
     * @param dbid -1 이면 SELECT 안 붙임 (MULTI, EXEC, PING)
     */
    void feed(int dbid, List<byte[]> argv) {
        if (!buffer.hasBacklog() && slaves.isEmpty()) {
            // AOF 만 켜져 있을 때도 명령마다 1 증가 (WAITAOF 용 오프셋)
            buffer.advanceWithoutBacklog();
            return;
        }
        if (dbid != -1 && slaveseldb != dbid) {
            buffer.feed(command(List.of(ascii("SELECT"), ascii(Integer.toString(dbid)))));
            slaveseldb = dbid;
        }
        buffer.feed(command(argv));
    }

    /**
     * 기동 시 마스터로 RDB 를 읽은 뒤 - 저장된 복제 ID 를 두 번째 ID 로 (loadDataFromDisk 의 iAmMaster 쪽)
     * 로드하며 버린 지난 만료 키는 백로그에 DEL 로, 복제 정보가 없으면 백로그는 다시 버림
     */
    void afterMasterLoad(RdbLoader.Result loaded, List<byte[]> expiredKeys) {
        buffer.createBacklog();
        for (byte[] key : expiredKeys) {
            feed(0, List.of(ascii("DEL"), key));
        }
        if (loaded != null && loaded.status() == RdbLoader.Status.OK && loaded.replInfoValid()) {
            ids.restoreSecond(loaded.replId(), loaded.replOffset());
            buffer.rebase(loaded.replOffset());
            noSlavesSince = clock.getAsLong();
        } else {
            buffer.freeBacklog();
        }
    }

    // ---------------------------------------------------------------- 명령

    /** REPLCONF ACK <offset> [FACK <aofofs>] - 응답 없음 */
    RespValue ack(Client client, List<byte[]> args, int index) {
        if (!(client.replica() instanceof ReplicaLink slave)) {
            return RespValue.NO_REPLY;
        }
        OptionalLong offset = Numbers.parseLong(args.get(index + 1));
        if (offset.isEmpty()) {
            return RespValue.NO_REPLY;
        }
        if (offset.getAsLong() > slave.ackOffset) {
            slave.ackOffset = offset.getAsLong();
        }
        if (args.size() > index + 3 && text(args.get(index + 2)).equalsIgnoreCase("fack")) {
            OptionalLong aof = Numbers.parseLong(args.get(index + 3));
            if (aof.isEmpty()) {
                return RespValue.NO_REPLY;
            }
            if (aof.getAsLong() > slave.aofOffset) {
                slave.aofOffset = aof.getAsLong();
            }
        }
        slave.ackTime = clock.getAsLong();
        // 디스크리스면 ACK 가 전송 완료 감지보다 먼저 올 수 있음 - 바로 확인
        if (socketTransfer != null && slave.state == ReplicaLink.State.WAIT_BGSAVE_END) {
            checkSocketChildDone();
        }
        if (slave.startStreamOnAck && slave.state == ReplicaLink.State.ONLINE) {
            startCommandStream(slave);
        }
        return RespValue.NO_REPLY;
    }

    /**
     * syncCommand 중 레플리카 쪽 확인(페일오버·NOMASTERLINK) 뒤 부분
     * 부분 동기화 시도 → 안 되면 전체 동기화 (BGSAVE 붙기·디스크리스 대기·새 BGSAVE)
     */
    RespValue sync(Client client, List<byte[]> argv) {
        boolean psync = text(argv.get(0)).equalsIgnoreCase("psync");
        // 묶음 앞 명령의 응답이 아직 안 나감 - 버퍼가 섞임
        if (client.hasPendingReplies()) {
            return new RespValue.Err("ERR SYNC and PSYNC are invalid with pending output");
        }
        if ((client.replicaReq() & Client.REQ_RDB_MASK) != 0 && (client.replicaCapa() & Client.CAPA_EOF) == 0) {
            return new RespValue.Err("ERR Filtered replica requires EOF capability");
        }

        ReplicaLink slave = newLink(client);
        log("레플리카 %s 가 동기화를 요청했습니다", slave.name());
        events.add("sync", slave.name(), psync ? "PSYNC " + text(argv.get(1)) + " " + text(argv.get(2)) : "SYNC");

        if (psync) {
            OptionalLong offset = Numbers.parseLong(argv.get(2));
            if (offset.isEmpty()) {
                log("레플리카 %s 가 잘못된 오프셋으로 동기화를 요청했습니다", slave.name());
                slave.writer.stop();
                return Errors.notAnInteger();
            }
            if (tryPartialResync(slave, text(argv.get(1)), offset.getAsLong())) {
                statSyncPartialOk++;
                return RespValue.NO_REPLY;
            }
            if (argv.get(1).length == 0 || argv.get(1)[0] != '?') {
                statSyncPartialErr++;
            }
        } else {
            // 옛 프로토콜 (redis-cli --replica 등) - ACK 안 옴
            slave.prePsync = true;
        }

        // 전체 동기화
        statSyncFull++;
        slave.state = ReplicaLink.State.WAIT_BGSAVE_START;
        attach(slave);

        // 백로그를 처음 만들 때는 새 복제 이력 - 새 ID
        if (slaves.size() == 1 && !buffer.hasBacklog()) {
            ids.change();
            ids.clearSecond();
            buffer.createBacklog();
            log("복제 백로그를 만들었습니다. 새 복제 ID 는 '%s', '%s' 입니다", ids.replid(), ids.replid2());
            events.add("backlog", "-", "Replication backlog created, new replication ID " + ids.replid().substring(0, 8) + "…");
        }

        if (children.diskBgsaveActive()) {
            // 1) 디스크 BGSAVE 진행 중 - 그 시점부터 차이를 쌓는 레플리카가 있으면 같이 탐
            ReplicaLink same = null;
            for (ReplicaLink other : slaves) {
                if (other.state == ReplicaLink.State.WAIT_BGSAVE_END
                        && (!other.client.rdbOnly() || client.rdbOnly())) {
                    same = other;
                    break;
                }
            }
            if (same != null
                    && (client.replicaCapa() & same.client.replicaCapa()) == same.client.replicaCapa()
                    && client.replicaReq() == same.client.replicaReq()) {
                if (!client.rdbOnly()) {
                    buffer.copyReference(same, slave);
                }
                setupFullResync(slave, same.psyncInitialOffset);
                log("진행 중인 BGSAVE 가 끝나기를 기다립니다");
            } else {
                log("진행 중인 BGSAVE 에 붙을 수 없어 다음 BGSAVE 를 기다립니다");
            }
        } else if (socketTransfer != null) {
            // 2) 디스크리스 전송 중 - 다음 차례
            log("진행 중인 BGSAVE 가 소켓 대상이라 다음 BGSAVE 를 기다립니다");
        } else if (config.disklessSync() && (client.replicaCapa() & Client.CAPA_EOF) != 0
                && config.disklessSyncDelay() > 0) {
            // 3) 디스크리스 - 다른 레플리카를 기다렸다가 replicationCron 에서 시작
            log("디스크리스 동기화용 BGSAVE 를 잠시 미룹니다");
        } else if (!hasActiveChildProcess()) {
            startBgsaveForReplication(client.replicaCapa(), client.replicaReq());
        } else {
            log("다른 백그라운드 작업이 있어 복제용 BGSAVE 를 미룹니다");
        }
        return RespValue.NO_REPLY;
    }

    /** ROLE 의 마스터 쪽 - master, 오프셋, 온라인 레플리카 (주소, 포트, ACK 오프셋) */
    RespValue role() {
        List<RespValue> replicas = new ArrayList<>();
        for (ReplicaLink slave : slaves) {
            String ip = slave.client.announcedIp() != null ? slave.client.announcedIp() : slave.client.peerIp();
            if (ip == null || slave.state != ReplicaLink.State.ONLINE) {
                continue;
            }
            replicas.add(RespValue.Array.of(
                    RespValue.BulkString.of(ip),
                    RespValue.BulkString.of(Long.toString(slave.client.listeningPort())),
                    RespValue.BulkString.of(Long.toString(slave.ackOffset))));
        }
        return RespValue.Array.of(
                RespValue.BulkString.of("master"),
                new RespValue.Int(buffer.masterReplOffset()),
                new RespValue.Array(replicas));
    }

    // ---------------------------------------------------------------- 동기화

    /** masterTryPartialResynchronization - 백로그에 원하는 위치가 있으면 +CONTINUE */
    private boolean tryPartialResync(ReplicaLink slave, String requestedId, long offset) {
        if (!requestedId.equalsIgnoreCase(ids.replid())
                && (!requestedId.equalsIgnoreCase(ids.replid2()) || offset > ids.secondReplidOffset())) {
            if (!requestedId.startsWith("?")) {
                if (!requestedId.equalsIgnoreCase(ids.replid()) && !requestedId.equalsIgnoreCase(ids.replid2())) {
                    log("부분 동기화 거절: 복제 ID 불일치 (레플리카 요청 '%s', 내 ID '%s', '%s')",
                            requestedId, ids.replid(), ids.replid2());
                    events.add("partial", slave.name(), "Partial resynchronization not accepted: Replication ID mismatch");
                } else {
                    log("부분 동기화 거절: 두 번째 ID 의 요청 오프셋 %d, 응할 수 있는 건 %d 까지",
                            offset, ids.secondReplidOffset());
                    events.add("partial", slave.name(), "Partial resynchronization not accepted: second ID valid up to offset " + ids.secondReplidOffset());
                }
            } else {
                log("레플리카 %s 가 전체 동기화를 요청했습니다", slave.name());
            }
            return false;
        }
        if (!buffer.hasBacklog() || offset < buffer.backlogOffset()
                || offset > buffer.backlogOffset() + buffer.histlen()) {
            log("백로그가 모자라 레플리카 %s 와 부분 동기화할 수 없습니다 (요청 %d)", slave.name(), offset);
            events.add("partial", slave.name(), "Unable to partial resync for lack of backlog (request was: " + offset + ")");
            if (offset > buffer.masterReplOffset()) {
                log("경고: 레플리카 %s 가 마스터 오프셋보다 큰 오프셋으로 PSYNC 했습니다", slave.name());
            }
            return false;
        }

        slave.state = ReplicaLink.State.ONLINE;
        slave.ackTime = clock.getAsLong();
        slave.startStreamOnAck = false;
        attach(slave);
        boolean psync2 = (slave.client.replicaCapa() & Client.CAPA_PSYNC2) != 0;
        slave.writer.outOfBand(ascii(psync2 ? "+CONTINUE " + ids.replid() + "\r\n" : "+CONTINUE\r\n"));
        slave.streamFrom(offset - 1);
        long length = buffer.referenceFrom(slave, offset);
        log("레플리카 %s 의 부분 동기화를 받아들였습니다. 오프셋 %d 부터 백로그 %d 바이트를 보냅니다",
                slave.name(), offset, length);
        events.add("partial", slave.name(), "+CONTINUE, sending " + length + " bytes of backlog starting from offset " + offset);
        return true;
    }

    /**
     * replicationSetupSlaveForFullResync - 이 오프셋부터의 차이를 쌓기 시작
     * SELECT 를 다시 내도록 slaveseldb 초기화
     */
    private void setupFullResync(ReplicaLink slave, long offset) {
        events.add("full", slave.name(), "+FULLRESYNC " + offset);
        slave.psyncInitialOffset = offset;
        slave.state = ReplicaLink.State.WAIT_BGSAVE_END;
        slave.streamFrom(offset);
        slaveseldb = -1;
        if (!slave.prePsync) {
            slave.writer.outOfBand(ascii("+FULLRESYNC " + ids.replid() + " " + offset + "\r\n"));
        }
    }

    /** startBgsaveForReplication - 디스크리스면 소켓, 아니면 dump.rdb */
    private void startBgsaveForReplication(int mincapa, int req) {
        boolean socketTarget = (config.disklessSync() || (req & Client.REQ_RDB_MASK) != 0)
                && (mincapa & Client.CAPA_EOF) != 0;
        log("복제용 BGSAVE 를 시작합니다. 대상: %s", socketTarget ? "레플리카 소켓" : "디스크");
        events.add("rdb", "-", socketTarget ? "Starting BGSAVE for SYNC with target: replicas sockets" : "Starting BGSAVE for SYNC with target: disk");

        boolean started = socketTarget ? saveToReplicaSockets(req) : children.startDiskBgsave();
        if (!started) {
            log("복제용 BGSAVE 실패");
            for (ReplicaLink slave : List.copyOf(slaves)) {
                if (slave.state == ReplicaLink.State.WAIT_BGSAVE_START) {
                    detach(slave);
                    slave.client.replica(null);
                    slave.writer.outOfBand(ascii("-ERR BGSAVE failed, replication can't continue\r\n"));
                    slave.writer.closeAfterWrites();
                }
            }
            return;
        }
        if (!socketTarget) {
            for (ReplicaLink slave : slaves) {
                if (slave.state == ReplicaLink.State.WAIT_BGSAVE_START && slave.client.replicaReq() == req) {
                    setupFullResync(slave, buffer.masterReplOffset());
                }
            }
        }
    }

    /**
     * rdbSaveToSlavesSockets - 직렬화는 지금 (fork 시점), EOF·CRC64 와 전송은 다른 스레드
     * 받은 레플리카 모두 다 쓰면(또는 끊기면) 끝
     */
    private boolean saveToReplicaSockets(int req) {
        if (hasActiveChildProcess()) {
            return false;
        }
        List<ReplicaLink> targets = new ArrayList<>();
        for (ReplicaLink slave : slaves) {
            if (slave.state == ReplicaLink.State.WAIT_BGSAVE_START && slave.client.replicaReq() == req) {
                targets.add(slave);
                setupFullResync(slave, buffer.masterReplOffset());
            }
        }
        Runtime runtime = Runtime.getRuntime();
        RdbWriter.Body body = RdbWriter.serialize(keyspace, clock.getAsLong(),
                runtime.totalMemory() - runtime.freeMemory(), false, saveInfo.get(),
                (req & Client.REQ_RDB_EXCLUDE_DATA) == 0);
        String mark = ReplicationIds.randomHex(Replicator.EOF_MARK_SIZE);
        byte[] prefix = ascii("$EOF:" + mark + "\r\n");
        byte[] suffix = ascii(mark);

        CompletableFuture<byte[]> payload = CompletableFuture.supplyAsync(body::finish, rdbThread);
        Map<ReplicaLink, CompletableFuture<Void>> transfers = new LinkedHashMap<>();
        for (ReplicaLink slave : targets) {
            CompletableFuture<Void> done = new CompletableFuture<>();
            transfers.put(slave, done);
            payload.whenComplete((bytes, error) -> {
                if (error != null) {
                    done.completeExceptionally(error);
                } else {
                    slave.writer.rdb(prefix, bytes, suffix, done);
                }
            });
        }
        socketPayload = payload;
        socketTransfers = transfers;
        // 전부 끝나면(성공·실패 무관) 완료 - 결과 판정은 checkSocketChildDone
        socketTransfer = CompletableFuture.allOf(transfers.values().stream()
                .map(f -> f.exceptionally(e -> null))
                .toArray(CompletableFuture[]::new));
        return true;
    }

    /**
     * checkChildrenDone 의 소켓 쪽 - 전송이 끝났으면 결과 판정
     * 직렬화 실패 - 자식 비정상 종료와 같음, 기다리던 레플리카 전부 끊음 (bgsaveerr)
     * 레플리카별 쓰기 실패 - 그 레플리카만 끊음 (rdbPipeReadHandler 의 write error), RDB 못 받은 채 온라인 방지
     */
    void checkSocketChildDone() {
        if (socketTransfer == null || !socketTransfer.isDone()) {
            return;
        }
        boolean payloadOk = !socketPayload.isCompletedExceptionally();
        Map<ReplicaLink, CompletableFuture<Void>> transfers = socketTransfers;
        socketTransfer = null;
        socketPayload = null;
        socketTransfers = Map.of();
        if (payloadOk) {
            transfers.forEach((slave, done) -> {
                if (done.isCompletedExceptionally() && !slave.freed) {
                    log("디스크리스 RDB 전송 중 쓰기 오류: %s", slave.name());
                    free(slave, "diskless RDB transfer failed");
                }
            });
        } else {
            log("디스크리스 BGSAVE 직렬화 실패");
        }
        backgroundSaveDone(payloadOk, true);
    }

    /**
     * updateSlavesWaitingBgsave - BGSAVE 가 끝남
     * 소켓이면 이미 다 보냄 → 온라인 (스트림은 첫 ACK 뒤), 디스크면 파일 전송 시작
     */
    void backgroundSaveDone(boolean ok, boolean socket) {
        for (ReplicaLink slave : List.copyOf(slaves)) {
            if (slave.state != ReplicaLink.State.WAIT_BGSAVE_END) {
                continue;
            }
            if (!ok) {
                log("동기화 실패: BGSAVE 가 실패했습니다");
                free(slave, "BGSAVE failed");
                continue;
            }
            if (socket) {
                log("레플리카 %s 로 RDB 를 소켓으로 다 보냈습니다. 스트림은 REPLCONF ACK 를 받은 뒤 시작합니다",
                        slave.name());
                events.add("rdb", slave.name(), "Streamed RDB transfer succeeded, waiting for REPLCONF ACK");
                if (!putOnline(slave)) {
                    free(slave, "rdb-only transfer done");
                    continue;
                }
                slave.startStreamOnAck = true;
            } else {
                FileChannel channel;
                long size;
                try {
                    channel = FileChannel.open(children.rdbFile(), StandardOpenOption.READ);
                    size = channel.size();
                } catch (IOException e) {
                    log("동기화 실패: BGSAVE 뒤 RDB 를 열 수 없습니다: %s", e.getMessage());
                    free(slave, "can't open RDB file");
                    continue;
                }
                slave.state = ReplicaLink.State.SEND_BULK;
                slave.writer.file(ascii("$" + size + "\r\n"), channel,
                        () -> executor.accept(() -> bulkSent(slave)));
            }
        }
    }

    /** sendBulkToSlave 끝 - 파일 다 보냄 */
    private void bulkSent(ReplicaLink slave) {
        if (slave.freed) {
            return;
        }
        if (!putOnline(slave)) {
            free(slave, "rdb-only transfer done");
            return;
        }
        startCommandStream(slave);
    }

    /** replicaPutOnline - rdb-only 면 false (끊을 차례) */
    private boolean putOnline(ReplicaLink slave) {
        if (slave.client.rdbOnly()) {
            slave.state = ReplicaLink.State.RDB_TRANSMITTED;
            log("RDB 전송 완료 - RDB 만 원하는 레플리카 %s 는 곧 끊습니다", slave.name());
            return false;
        }
        slave.state = ReplicaLink.State.ONLINE;
        slave.ackTime = clock.getAsLong();
        log("레플리카 %s 와 동기화 성공", slave.name());
        events.add("online", slave.name(), "Synchronization succeeded, streaming after offset " + slave.queuedOffset);
        return true;
    }

    /** replicaStartCommandStream - 쌓아 둔 스트림을 이제 보냄 */
    private void startCommandStream(ReplicaLink slave) {
        slave.startStreamOnAck = false;
    }

    // ---------------------------------------------------------------- 주기 작업

    /**
     * beforeSleep 의 handleClientsWithPendingWrites - 레플리카 몫
     * 다 쓴 블록 참조 넘기기 → 새 스트림 바이트 넘기기
     */
    void beforeSleep() {
        for (ReplicaLink slave : List.copyOf(slaves)) {
            if (!slave.canFeed() || slave.freed) {
                continue;
            }
            buffer.advance(slave, slave.writer.written());
            if (!slave.streaming()) {
                continue;
            }
            long end = buffer.masterReplOffset();
            if (end > slave.queuedOffset && buffer.hasBacklog()) {
                slave.writer.stream(buffer.copySince(slave.queuedOffset), end);
                slave.queuedOffset = end;
            }
        }
    }

    /** replicationCron 의 마스터 부분 - PING, 줄바꿈, 타임아웃, 백로그 해제, 미룬 BGSAVE */
    void cron(long now) {
        // 스트림에 PING - 레플리카가 마스터 타임아웃을 잴 수 있게 (오프셋도 늘어남), shared.ping 은 소문자
        if (cronLoops % config.pingPeriod() == 0 && !slaves.isEmpty()) {
            feed(-1, List.of(ascii("ping")));
        }

        // RDB 를 기다리는 레플리카엔 줄바꿈 - 오프셋 밖, 연결만 살림
        for (ReplicaLink slave : slaves) {
            boolean presync = slave.state == ReplicaLink.State.WAIT_BGSAVE_START
                    || (slave.state == ReplicaLink.State.WAIT_BGSAVE_END && socketTransfer == null);
            if (presync) {
                slave.writer.outOfBand(NEWLINE);
            }
        }

        // 타임아웃
        for (ReplicaLink slave : List.copyOf(slaves)) {
            if (slave.state == ReplicaLink.State.ONLINE) {
                if (slave.prePsync) {
                    continue;
                }
                if (now - slave.ackTime > config.timeout()) {
                    log("응답 없는 레플리카를 끊습니다 (스트리밍): %s", slave.name());
                    free(slave, "timeout, no REPLCONF ACK");
                    continue;
                }
            }
            // 디스크리스 전송이 막힌 레플리카 - 쓰기가 끝나지 않은 채 repl-timeout 넘김
            if (slave.state == ReplicaLink.State.WAIT_BGSAVE_END && socketTransfer != null) {
                long progress = slave.writer.lastProgress();
                if (progress != 0 && now - progress > config.timeout()) {
                    log("응답 없는 레플리카를 끊습니다 (전체 동기화): %s", slave.name());
                    free(slave, "timeout writing full sync");
                }
            }
        }

        // 레플리카 없이 오래되면 백로그 해제 - 이후 쓰기가 오프셋을 안 늘리므로 ID 도 새로
        if (slaves.isEmpty() && config.backlogTtl() > 0 && buffer.hasBacklog() && !following.getAsBoolean()) {
            long idle = now - noSlavesSince;
            if (idle > config.backlogTtl()) {
                ids.change();
                ids.clearSecond();
                buffer.freeBacklog();
                log("레플리카 없이 %d초가 지나 복제 백로그를 해제했습니다", config.backlogTtl());
                events.add("backlog", "-", "Replication backlog freed after " + config.backlogTtl() + " seconds without connected replicas");
            }
        }

        startPendingFork();
        cronLoops++;
    }

    /** replicationStartPendingFork - 기다리는 레플리카가 있고, 디스크리스면 지연이 지났을 때 */
    private void startPendingFork() {
        if (hasActiveChildProcess()) {
            return;
        }
        long now = clock.getAsLong();
        long maxIdle = 0;
        int waiting = 0;
        int mincapa = 0;
        int req = 0;
        boolean first = true;
        for (ReplicaLink slave : slaves) {
            if (slave.state != ReplicaLink.State.WAIT_BGSAVE_START) {
                continue;
            }
            if (first) {
                req = slave.client.replicaReq();
            } else if (req != slave.client.replicaReq()) {
                continue;
            }
            maxIdle = Math.max(maxIdle, now - slave.client.lastInteraction());
            waiting++;
            mincapa = first ? slave.client.replicaCapa() : (mincapa & slave.client.replicaCapa());
            first = false;
        }
        if (waiting > 0 && (!config.disklessSync()
                || (config.disklessSyncMaxReplicas() > 0 && waiting >= config.disklessSyncMaxReplicas())
                || maxIdle >= config.disklessSyncDelay())) {
            startBgsaveForReplication(mincapa, req);
        }
    }

    // ---------------------------------------------------------------- 연결

    /** disconnectSlaves */
    void disconnectSlaves() {
        for (ReplicaLink slave : List.copyOf(slaves)) {
            free(slave, "master changed, resync");
        }
    }

    /** replicationUnsetMaster 의 마스터 쪽 - 하위 레플리카 끊고 스트림 DB·무레플리카 시각 초기화 */
    void afterPromotion() {
        disconnectSlaves();
        slaveseldb = -1;
        noSlavesSince = clock.getAsLong();
    }

    /** 연결이 끊김 - 커넥션 스레드가 알림 */
    void clientClosed(Client client) {
        if (client.replica() instanceof ReplicaLink slave) {
            free(slave, "connection closed");
        }
    }

    /** 레플리카가 보낸 빈 줄 - ACK 시각 갱신 (RDB 로드 중인 레플리카의 살아 있음 신호) */
    void replicaNewline(Client client) {
        if (client.replica() instanceof ReplicaLink slave) {
            slave.ackTime = clock.getAsLong();
        }
    }

    /** 레플리카 연결로 온 명령이 응답을 만들었음 - 복제 링크는 응답용이 아니라 끊음 */
    void replicaGeneratedReply(Client client, String command) {
        if (client.replica() instanceof ReplicaLink slave) {
            log("레플리카 %s 가 응답이 있는 명령 '%s' 를 보내 연결을 끊습니다", slave.name(), command);
            free(slave, "replica sent a command with a reply");
        }
    }

    /** 서버 종료 - 레플리카 전부 끊고 RDB 스레드 정리 */
    void close() {
        for (ReplicaLink slave : List.copyOf(slaves)) {
            free(slave, "shutdown");
        }
        rdbThread.shutdownNow();
    }

    private ReplicaLink newLink(Client client) {
        ReplicaLink[] holder = new ReplicaLink[1];
        Socket socket = client.socket();
        ReplicaWriter writer;
        try {
            writer = new ReplicaWriter("glass-redis-replica-" + client.id(),
                    socket == null ? java.io.OutputStream.nullOutputStream() : socket.getOutputStream(),
                    clock, client::close, () -> executor.accept(() -> free(holder[0], "소켓 쓰기 실패")));
        } catch (IOException e) {
            throw new IllegalStateException("레플리카 소켓을 쓸 수 없음", e);
        }
        ReplicaLink slave = new ReplicaLink(client, writer);
        holder[0] = slave;
        writer.start(buffer.masterReplOffset());
        return slave;
    }

    private void attach(ReplicaLink slave) {
        slave.client.replica(slave);
        slaves.add(slave);
    }

    private void detach(ReplicaLink slave) {
        if (slaves.remove(slave)) {
            buffer.release(slave);
            if (slaves.isEmpty()) {
                noSlavesSince = clock.getAsLong();
            }
        }
    }

    /**
     * freeClient 의 레플리카 부분
     *
     * @param reason 화면에 남길 이유
     */
    private void free(ReplicaLink slave, String reason) {
        if (slave == null || slave.freed) {
            return;
        }
        slave.freed = true;
        events.add("dropped", slave.name(), reason + " (state " + stateName(slave) + ")");
        // 이 RDB 를 기다리는 레플리카가 더는 없으면 디스크 BGSAVE 중단 - save 규칙 있으면 파일이 중요하니 둠
        if (children.saveRulesEmpty() && slave.state == ReplicaLink.State.WAIT_BGSAVE_END
                && children.diskBgsaveActive() && !anyOtherWaitingRdb(slave)) {
            children.killDiskBgsave();
        }
        detach(slave);
        slave.writer.stop();
        slave.client.close();
    }

    // ---------------------------------------------------------------- 관측

    /** INFO 의 slaveN state 이름 */
    private static String stateName(ReplicaLink slave) {
        return switch (slave.state) {
            case WAIT_BGSAVE_START, WAIT_BGSAVE_END -> "wait_bgsave";
            case SEND_BULK -> "send_bulk";
            case ONLINE -> "online";
            case RDB_TRANSMITTED -> "rdb_transmitted";
        };
    }

    /** 대시보드용 레플리카 목록 */
    List<ReplicationSnapshot.Replica> replicaViews(long now) {
        List<ReplicationSnapshot.Replica> replicas = new ArrayList<>();
        for (ReplicaLink slave : slaves) {
            replicas.add(new ReplicationSnapshot.Replica(slave.client.id(), slave.name(),
                    slave.state == ReplicaLink.State.WAIT_BGSAVE_START ? "wait_bgsave_start" : stateName(slave),
                    slave.ackOffset, now - slave.ackTime, slave.writer.written(), buffer.outputBufferUsage(slave),
                    slave.startStreamOnAck));
        }
        return replicas;
    }

    /** anyOtherSlaveWaitRdb */
    private boolean anyOtherWaitingRdb(ReplicaLink except) {
        for (ReplicaLink slave : slaves) {
            if (slave != except && slave.state == ReplicaLink.State.WAIT_BGSAVE_END) {
                return true;
            }
        }
        return false;
    }

    /** checkClientOutputBufferLimits - 새 블록이 생길 때만 */
    private void checkOutputBufferLimit(ReplicationBuffer.Ref ref) {
        ReplicaLink slave = (ReplicaLink) ref;
        if (slave.freed || slave.closeAsap) {
            return;
        }
        long used = buffer.outputBufferUsage(slave);
        boolean hard = config.outputHardLimit() > 0 && used >= config.outputHardLimit();
        boolean soft = config.outputSoftLimit() > 0 && used >= config.outputSoftLimit();
        long now = clock.getAsLong();
        if (soft) {
            if (slave.softLimitReachedTime == 0) {
                slave.softLimitReachedTime = now;
                soft = false;
            } else if (now - slave.softLimitReachedTime <= config.outputSoftSeconds()) {
                soft = false;
            }
        } else {
            slave.softLimitReachedTime = 0;
        }
        if (soft || hard) {
            log("레플리카 %s 의 출력 버퍼가 한도를 넘어 곧 끊습니다", slave.name());
            // 버퍼 순회 중이라 끊기는 나중에 (freeClientAsync)
            slave.closeAsap = true;
            executor.accept(() -> free(slave, "output buffer limit reached"));
        }
    }

    private boolean hasActiveChildProcess() {
        return children.active() || socketTransfer != null;
    }
}

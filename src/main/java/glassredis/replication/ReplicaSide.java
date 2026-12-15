package glassredis.replication;

import glassredis.command.Client;
import glassredis.command.Numbers;
import glassredis.observe.ReplicationSnapshot;
import glassredis.persistence.RdbLoader;
import glassredis.resp.RespValue;
import glassredis.store.Keyspace;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static glassredis.replication.Wire.ascii;
import static glassredis.replication.Wire.command;
import static glassredis.replication.Wire.log;
import static glassredis.replication.Wire.text;

/**
 * 레플리카 역할 - 다른 마스터를 따라감 (replication.c 의 SLAVE 부분)
 * 접속·핸드셰이크·RDB 수신은 MasterLink 스레드, 그 결과 반영과 스트림 실행은 여기서 실행 스레드로
 *
 * <pre>
 *   REPLICAOF ─▶ MasterLink 접속 ─▶ PSYNC ─┬─ +FULLRESYNC ─▶ RDB 로드 ─┐
 *                                          └─ +CONTINUE ───────────────┴─▶ CONNECTED ─▶ 스트림 실행·중계
 * </pre>
 */
final class ReplicaSide {

    /** repl_state - ROLE 에 보이는 이름은 stateName() */
    enum ReplState { NONE, CONNECT, CONNECTING, HANDSHAKE, TRANSFER, CONNECTED }

    /** server.master - 연결된 마스터 클라이언트 */
    private static final class MasterClient {
        final MasterLink link;
        final Client client;
        String replid;
        /** reploff - 처리까지 끝낸 스트림 위치 */
        long reploff;
        /** 스트림 첫 바이트 앞의 오프셋 - 받은 바이트 수 더하면 위치 */
        final long streamBase;
        /** CLIENT_PRE_PSYNC - SYNC 로 붙음, ACK 안 보냄 */
        final boolean prePsync;
        long lastInteraction;
        /** MULTI 이후 쌓는 명령 - null 이면 MULTI 아님 */
        List<List<byte[]>> multi;
        /** 받았지만 아직 하위 레플리카로 안 넘긴 원본 */
        final ByteArrayOutputStream unproxied = new ByteArrayOutputStream();
        long proxied;

        MasterClient(MasterLink link, String replid, long reploff, long now) {
            this.link = link;
            this.client = new Client(-1, null, now);
            this.client.master(true);
            this.replid = replid;
            this.reploff = reploff;
            this.streamBase = reploff;
            this.prePsync = reploff == -1;
            this.lastInteraction = now;
            this.proxied = reploff;
        }
    }

    /** server.cached_master - 끊긴 마스터의 ID 와 위치, PSYNC 로 이어 받기 시도 */
    private record CachedMaster(String replid, long reploff) {
    }

    private final Replicator.Config config;
    private final Keyspace keyspace;
    private final Replicator.Children children;
    /** 실행 스레드 큐 - 링크 스레드 콜백을 실행 스레드로 */
    private final Consumer<Runnable> executor;
    /** server.unixtime */
    private final LongSupplier clock;
    private final ReplicationIds ids;
    /** 하위 레플리카 - 마스터가 바뀌면 끊고, 받은 스트림은 그 버퍼로 중계 */
    private final MasterSide masterSide;
    private final ReplicationBuffer buffer;
    private final ReplicationEvents events;

    private Replicator.ReplicaHost host;
    /** server.masterhost - null 이면 마스터 */
    private String masterHost;
    private int masterPort;
    private ReplState replState = ReplState.NONE;
    private MasterLink link;
    private MasterClient master;
    private CachedMaster cachedMaster;
    /** server.master_replid, master_initial_offset - +FULLRESYNC 로 받은 값 */
    private String masterReplid;
    private long masterInitialOffset = -1;
    /** server.repl_down_since */
    private long downSince;

    ReplicaSide(Replicator.Config config, Keyspace keyspace, Replicator.Children children,
                Consumer<Runnable> executor, LongSupplier clock, ReplicationIds ids, MasterSide masterSide) {
        this.config = config;
        this.keyspace = keyspace;
        this.children = children;
        this.executor = executor;
        this.clock = clock;
        this.ids = ids;
        this.masterSide = masterSide;
        this.buffer = masterSide.buffer();
        this.events = masterSide.events();
    }

    void host(Replicator.ReplicaHost host) {
        this.host = host;
    }

    /** server.masterhost != NULL */
    boolean following() {
        return masterHost != null;
    }

    /** repl_state == REPL_STATE_CONNECTED */
    boolean connected() {
        return replState == ReplState.CONNECTED;
    }

    /** rdbPopulateSaveInfo 의 레플리카 조건 - 마스터(캐시 포함)가 있음 */
    boolean hasMaster() {
        return master != null || cachedMaster != null;
    }

    /** 레플리카에 쓰기 거부 - replica-read-only 이고 마스터가 보낸 게 아닐 때 */
    boolean deniesWrite(Client client) {
        return masterHost != null && config.replicaReadOnly() && !client.isMaster();
    }

    // ---------------------------------------------------------------- 명령

    /** REPLICAOF host port | NO ONE */
    RespValue replicaof(Client client, List<byte[]> args) {
        if (text(args.get(0)).equalsIgnoreCase("no") && text(args.get(1)).equalsIgnoreCase("one")) {
            if (masterHost != null) {
                unsetMaster();
                log("마스터 모드로 바뀌었습니다 (사용자 요청)");
            }
            return RespValue.OK;
        }
        if (client.isReplica()) {
            return new RespValue.Err("ERR Command is not valid when client is a replica.");
        }
        OptionalLong port = Numbers.parseLong(args.get(1));
        if (port.isEmpty() || port.getAsLong() < 0 || port.getAsLong() > 65535) {
            return new RespValue.Err("ERR Invalid master port");
        }
        String hostName = text(args.get(0));
        if (masterHost != null && masterHost.equalsIgnoreCase(hostName) && masterPort == port.getAsLong()) {
            log("REPLICAOF 가 이미 연결된 마스터와 같아 아무것도 하지 않습니다");
            return new RespValue.SimpleString("OK Already connected to specified master");
        }
        setMaster(hostName, (int) port.getAsLong());
        log("REPLICAOF %s:%d 설정 (사용자 요청)", masterHost, masterPort);
        return RespValue.OK;
    }

    /**
     * PSYNC replid offset FAILOVER - 내 마스터가 나를 새 마스터로 넘김
     *
     * @return 거절 에러, 승격했으면 null
     */
    RespValue failover(String requestedId) {
        log("레플리카 ID %s 로 페일오버 요청을 받았습니다", requestedId);
        if (masterHost == null) {
            return new RespValue.Err("ERR PSYNC FAILOVER can't be sent to a master.");
        }
        if (!requestedId.equalsIgnoreCase(ids.replid())) {
            return new RespValue.Err("ERR PSYNC FAILOVER replid must match my replid.");
        }
        unsetMaster();
        log("마스터 모드로 바뀌었습니다 (페일오버 요청)");
        return null;
    }

    /** REPLCONF GETACK - 마스터가 지금 ACK 를 달라고 함, 레플리카일 때만 */
    void getack() {
        if (masterHost != null && master != null) {
            sendAck();
        }
    }

    /** ROLE 의 레플리카 쪽 - slave, 마스터 주소, 포트, 연결 상태, 처리한 오프셋 (마스터 없으면 -1) */
    RespValue role() {
        return RespValue.Array.of(
                RespValue.BulkString.of("slave"),
                RespValue.BulkString.of(masterHost),
                new RespValue.Int(masterPort),
                RespValue.BulkString.of(stateName()),
                new RespValue.Int(master != null ? master.reploff : -1));
    }

    // ---------------------------------------------------------------- 역할 전환

    /**
     * 기동 시 replicaof 설정 - 저장된 RDB 의 복제 정보로 캐시된 마스터를 만들어 PSYNC 로 이어 받기 시도
     * (loadDataFromDisk 의 !iAmMaster 쪽)
     */
    void startAsReplica(String hostName, int port, RdbLoader.Result loaded) {
        masterHost = hostName;
        masterPort = port;
        keyspace.setReplica(true);
        if (loaded != null && loaded.status() == RdbLoader.Status.OK && loaded.replInfoValid()) {
            ids.adopt(loaded.replId());
            buffer.setMasterReplOffset(loaded.replOffset());
            cacheMasterUsingMyself();
        }
        replState = ReplState.CONNECT;
    }

    /** replicationSetMaster */
    private void setMaster(String hostName, int port) {
        boolean wasMaster = masterHost == null;
        masterHost = null;
        if (master != null) {
            freeMaster(true);
        }
        masterHost = hostName;
        masterPort = port;
        keyspace.setReplica(true);
        cancelHandshake();
        if (wasMaster) {
            cachedMaster = null;
            cacheMasterUsingMyself();
        }
        replState = ReplState.CONNECT;
        log("마스터 %s:%d 에 연결합니다", masterHost, masterPort);
        connectWithMaster();
    }

    /** replicationUnsetMaster - 데이터는 그대로, 복제 이력은 두 번째 ID 로 남김 */
    private void unsetMaster() {
        masterHost = null;
        if (master != null) {
            freeMaster(false);
        }
        cachedMaster = null;
        cancelHandshake();
        shiftReplicationId();
        masterSide.afterPromotion();
        replState = ReplState.NONE;
        downSince = 0;
        keyspace.setReplica(false);
        if (host != null) {
            host.afterSync();
        }
    }

    /** replicationCacheMasterUsingMyself - 자기 ID·오프셋으로 캐시된 마스터 */
    private void cacheMasterUsingMyself() {
        log("레플리카가 되기 전 내 복제 정보로 캐시된 마스터를 만듭니다. 새 마스터와 부분 동기화가 될 수도 있습니다");
        masterInitialOffset = buffer.masterReplOffset();
        cachedMaster = new CachedMaster(ids.replid(), buffer.masterReplOffset());
    }

    /** shiftReplicationId - 지금 ID 를 두 번째로 남기고 새 ID */
    private void shiftReplicationId() {
        ids.shift(buffer.masterReplOffset());
        log("두 번째 복제 ID 를 %s (오프셋 %d 까지 유효) 로, 새 복제 ID 는 %s", ids.replid2(), ids.secondReplidOffset(), ids.replid());
        events.add("id", masterHost == null ? "-" : masterHost + ":" + masterPort, "Setting secondary replication ID to " + ids.replid2().substring(0, 8) + "…, valid up to offset: " + ids.secondReplidOffset() + ". New replication ID is " + ids.replid().substring(0, 8) + "…");
    }

    // ---------------------------------------------------------------- 연결

    /**
     * connectWithMaster - 이름 조회가 끝나야 CONNECTING, 조회 중·조회 실패는 CONNECT 그대로
     * Redis 는 조회하는 동안 서버 전체가 멈춤, 여기선 링크 스레드에서 조회해 명령은 계속 처리
     */
    private void connectWithMaster() {
        Path dir = children.rdbFile() != null && children.rdbFile().getParent() != null
                ? children.rdbFile().getParent() : Path.of(".");
        link = new MasterLink(this, masterHost, masterPort, executor, clock, dir, config.timeout());
        events.add("link", masterHost + ":" + masterPort, "Connecting to MASTER");
        if (MasterLink.isAddress(masterHost)) {
            linkResolved(link);
        }
        link.start();
    }

    /** cancelReplicationHandshake - 진행 중 접속·전송 정리, 다음 cron 에 다시 */
    private void cancelHandshake() {
        if (link != null && (master == null || master.link != link)) {
            link.close();
            link = null;
        }
        if (replState == ReplState.CONNECTING || replState == ReplState.HANDSHAKE
                || replState == ReplState.TRANSFER) {
            replState = ReplState.CONNECT;
        }
    }

    // 링크 스레드가 실행 스레드로 부르는 것 - 낡은 링크면 무시

    /** 접속 시작 - 주소를 이미 알면 connectWithMaster 에서 바로 */
    boolean linkResolved(MasterLink from) {
        if (from != link) {
            return false;
        }
        if (replState == ReplState.CONNECT) {
            replState = ReplState.CONNECTING;
            log("MASTER <-> REPLICA 동기화 시작");
        }
        return true;
    }

    boolean linkConnected(MasterLink from) {
        if (from != link) {
            return false;
        }
        log("SYNC 용 연결이 맺어졌습니다");
        replState = ReplState.HANDSHAKE;
        return true;
    }

    int listeningPort() {
        return host == null ? 0 : host.listeningPort();
    }

    /** slaveTryPartialResynchronization 의 보내는 쪽 */
    String[] psyncArgs() {
        masterInitialOffset = -1;
        if (cachedMaster != null) {
            String offset = Long.toString(cachedMaster.reploff() + 1);
            log("부분 동기화를 시도합니다 (요청 %s:%s)", cachedMaster.replid(), offset);
            return new String[]{cachedMaster.replid(), offset};
        }
        log("부분 동기화 불가 (캐시된 마스터 없음)");
        return new String[]{"?", "-1"};
    }

    boolean fullResyncStarted(MasterLink from, String id, long offset) {
        if (from != link) {
            return false;
        }
        if (id == null && offset == -1 && masterReplid == null) {
            masterReplid = "0".repeat(Replicator.ID_SIZE);
        } else if (id == null) {
            log("마스터의 +FULLRESYNC 형식이 잘못됐습니다");
            masterReplid = "0".repeat(Replicator.ID_SIZE);
        } else {
            masterReplid = id;
            masterInitialOffset = offset;
            log("마스터에게서 전체 동기화: %s:%d", id, offset);
            events.add("full", masterHost + ":" + masterPort, "Full resync from master: " + id.substring(0, 8) + "…:" + offset);
        }
        replState = ReplState.TRANSFER;
        return true;
    }

    /** readSyncBulkPayload 끝 - 로드 성공하면 마스터 클라이언트 생성, CONNECTED */
    boolean loadFullSync(MasterLink from, Path received) {
        if (from != link) {
            return false;
        }
        // replicationAttachToNewMaster - 하위 레플리카도 새로 동기화하도록
        cachedMaster = null;
        masterSide.disconnectSlaves();
        buffer.freeBacklog();

        String failure = host.loadFromMaster(received);
        if (failure != null) {
            log("마스터 동기화 RDB 를 디스크에서 로드하지 못했습니다: %s", failure);
            cancelHandshake();
            return false;
        }
        master = new MasterClient(from, masterReplid, masterInitialOffset, clock.getAsLong());
        replState = ReplState.CONNECTED;
        downSince = 0;
        ids.adopt(master.replid);
        buffer.setMasterReplOffset(master.reploff);
        ids.clearSecond();
        if (!buffer.hasBacklog()) {
            buffer.createBacklog();
        }
        log("MASTER <-> REPLICA 동기화: 성공");
        events.add("online", masterHost + ":" + masterPort, "MASTER <-> REPLICA sync: Finished with success, offset " + master.reploff);
        // 디스크리스 RDB 는 첫 ACK 를 받아야 마스터가 스트림을 시작 - AOF 재시작보다 먼저 (FACK 없음)
        sendAck();
        host.afterSync();
        return true;
    }

    /** +CONTINUE - 캐시된 마스터를 되살림, ID 가 바뀌었으면 옛 ID 를 두 번째로 */
    Long continueResync(MasterLink from, String newId) {
        if (from != link || cachedMaster == null) {
            return null;
        }
        log("마스터와 부분 동기화 성공");
        events.add("partial", masterHost + ":" + masterPort, "Successful partial resynchronization with master, offset " + (cachedMaster.reploff() + 1));
        String id = cachedMaster.replid();
        if (newId != null && !newId.equals(id)) {
            log("마스터 복제 ID 가 %s 로 바뀌었습니다", newId);
            ids.masterChanged(id, newId, buffer.masterReplOffset());
            id = newId;
            masterSide.disconnectSlaves();
        }
        master = new MasterClient(from, id, cachedMaster.reploff(), clock.getAsLong());
        cachedMaster = null;
        replState = ReplState.CONNECTED;
        downSince = 0;
        if (!buffer.hasBacklog()) {
            buffer.createBacklog();
        }
        log("MASTER <-> REPLICA 동기화: 마스터가 부분 동기화를 받아들였습니다");
        return master.reploff;
    }

    /**
     * 마스터 스트림 실행 - processInputBuffer + commandProcessed
     * 명령마다 reploff 를 그 명령 끝 위치로, MULTI 안이면 EXEC 까지 미룸
     * 처리한 만큼 원본 그대로 백로그에 (하위 레플리카가 마스터와 같은 ID·오프셋을 씀)
     */
    void applyFromMaster(MasterLink from, List<MasterLink.Received> commands, byte[] raw) {
        if (master == null || master.link != from) {
            return;
        }
        master.lastInteraction = clock.getAsLong();
        master.unproxied.writeBytes(raw);
        keyspace.setMasterStream(true);
        try {
            for (MasterLink.Received received : commands) {
                List<byte[]> argv = received.argv();
                if (argv.isEmpty()) {
                    // 줄바꿈 - 위치는 다음 명령에서 같이 셈
                    continue;
                }
                long position = master.streamBase + received.consumed();
                String name = text(argv.get(0));
                if (master.multi != null) {
                    if (name.equalsIgnoreCase("EXEC")) {
                        List<List<byte[]>> queued = master.multi;
                        master.multi = null;
                        host.beginUnit();
                        for (List<byte[]> command : queued) {
                            runFromMaster(command);
                        }
                        host.endUnit();
                        master.reploff = position;
                    } else if (name.equalsIgnoreCase("DISCARD")) {
                        master.multi = null;
                        master.reploff = position;
                    } else if (name.equalsIgnoreCase("MULTI")) {
                        criticalError("ERR MULTI calls can not be nested", "multi");
                    } else {
                        master.multi.add(argv);
                    }
                } else if (name.equalsIgnoreCase("MULTI")) {
                    master.multi = new ArrayList<>();
                } else {
                    host.beginUnit();
                    runFromMaster(argv);
                    host.endUnit();
                    master.reploff = position;
                }
            }
        } finally {
            keyspace.setMasterStream(false);
        }
        long applied = master.reploff - master.proxied;
        if (applied > 0) {
            byte[] pending = master.unproxied.toByteArray();
            master.unproxied.reset();
            master.unproxied.write(pending, (int) applied, pending.length - (int) applied);
            master.proxied = master.reploff;
            // replicationFeedStreamFromMasterStream
            if (buffer.hasBacklog()) {
                buffer.feed(Arrays.copyOf(pending, (int) applied));
            }
        }
    }

    private void runFromMaster(List<byte[]> argv) {
        RespValue reply = host.executeFromMaster(master.client, argv);
        if (reply instanceof RespValue.Err err) {
            criticalError(err.message(), text(argv.get(0)));
        }
    }

    /** 마스터에게 에러를 돌려줄 상황 - 응답은 안 보내고 크게 기록 */
    private static void criticalError(String error, String command) {
        log("== CRITICAL == 이 레플리카가 마스터에게 에러를 보내려 합니다: '%s' (명령 '%s' 처리 후)", error, command);
    }

    /** replicationSendAck - REPLCONF ACK <reploff> [FACK <aofofs>] */
    private void sendAck() {
        if (master == null || master.link.writer() == null) {
            return;
        }
        long fsynced = host.fsyncedReploff();
        List<byte[]> argv = fsynced != -1
                ? List.of(ascii("REPLCONF"), ascii("ACK"), ascii(Long.toString(master.reploff)),
                ascii("FACK"), ascii(Long.toString(fsynced)))
                : List.of(ascii("REPLCONF"), ascii("ACK"), ascii(Long.toString(master.reploff)));
        master.link.writer().outOfBand(command(argv));
    }

    /** 링크 실패 - 연결됐던 마스터면 캐시하고 바로 재접속, 핸드셰이크 중이면 다음 cron 에 */
    void linkFailed(MasterLink from, String reason) {
        if (from != link) {
            return;
        }
        if (master != null && master.link == from) {
            log("마스터와의 연결이 끊겼습니다");
            events.add("link", masterHost + ":" + masterPort, "Connection with master lost, caching the disconnected master state");
            freeMaster(true);
            return;
        }
        if (reason != null) {
            log("마스터 동기화 실패: %s", reason);
        }
        cancelHandshake();
    }

    /** 마스터가 프로토콜을 어김 - 캐시 없이 끊음 (CLIENT_PROTOCOL_ERROR) */
    void masterProtocolError(MasterLink from, String reason) {
        if (master == null || master.link != from) {
            return;
        }
        log("%s - 마스터 연결을 끊고 캐시된 마스터도 버립니다", reason);
        freeMaster(false);
    }

    /** freeClient(server.master) - 캐시하면 바로 다시 접속 (replicationHandleMasterDisconnection) */
    private void freeMaster(boolean cache) {
        MasterClient old = master;
        master = null;
        old.link.close();
        if (link == old.link) {
            link = null;
        }
        if (cache) {
            log("끊긴 마스터의 상태를 캐시합니다");
            cachedMaster = new CachedMaster(old.replid, old.reploff);
        }
        replState = ReplState.CONNECT;
        downSince = clock.getAsLong();
        if (masterHost != null && cache) {
            log("마스터 %s:%d 에 다시 연결합니다", masterHost, masterPort);
            connectWithMaster();
        }
    }

    /** replicationCron 의 레플리카 부분 - 타임아웃, 재접속, ACK */
    void cron(long now) {
        if (masterHost == null) {
            return;
        }
        if ((replState == ReplState.CONNECTING || replState == ReplState.HANDSHAKE) && link != null
                && now - link.lastIo() > config.timeout()) {
            log("마스터 접속 타임아웃");
            cancelHandshake();
        }
        if (replState == ReplState.TRANSFER && link != null && now - link.lastIo() > config.timeout()) {
            log("마스터에게서 RDB 받기 타임아웃. 계속되면 repl-timeout 을 늘려 보세요");
            cancelHandshake();
        }
        if (replState == ReplState.CONNECTED && master != null && now - master.lastInteraction > config.timeout()) {
            log("마스터 타임아웃: 데이터도 PING 도 받지 못했습니다");
            freeMaster(true);
        }
        // link 있음 - 이름 조회 중
        if (replState == ReplState.CONNECT && link == null) {
            log("마스터 %s:%d 에 연결합니다", masterHost, masterPort);
            connectWithMaster();
        }
        if (master != null && !master.prePsync) {
            sendAck();
        }
    }

    /** 서버 종료 - 마스터 링크 닫음 */
    void close() {
        if (link != null) {
            link.close();
        }
    }

    // ---------------------------------------------------------------- 관측

    /** ROLE·INFO 의 master_link_status 쪽 이름 */
    private String stateName() {
        return switch (replState) {
            case NONE -> "none";
            case CONNECT -> "connect";
            case CONNECTING -> "connecting";
            case HANDSHAKE -> "handshake";
            case TRANSFER -> "sync";
            case CONNECTED -> "connected";
        };
    }

    /** 대시보드용 마스터 쪽 - 레플리카가 아니면 null */
    ReplicationSnapshot.Master view(long now) {
        if (masterHost == null) {
            return null;
        }
        return new ReplicationSnapshot.Master(masterHost, masterPort, stateName(),
                master != null ? master.reploff : -1,
                master != null ? now - master.lastInteraction : (link != null ? now - link.lastIo() : -1),
                cachedMaster != null ? cachedMaster.replid() : null,
                cachedMaster != null ? cachedMaster.reploff() : -1,
                replState == ReplState.CONNECTED || downSince == 0 ? 0 : now - downSince);
    }
}

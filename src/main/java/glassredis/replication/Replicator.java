package glassredis.replication;

import glassredis.command.Client;
import glassredis.command.Errors;
import glassredis.command.Numbers;
import glassredis.command.Replication;
import glassredis.observe.ReplicationSnapshot;
import glassredis.persistence.RdbLoader;
import glassredis.persistence.RdbWriter;
import glassredis.resp.RespReader;
import glassredis.resp.RespValue;
import glassredis.store.Keyspace;

import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static glassredis.replication.Wire.ascii;
import static glassredis.replication.Wire.text;

/**
 * 복제 - replication.c, 서버가 쓰는 창구
 * 한 서버가 두 역할을 같이 가짐 (체인 중간 레플리카)
 *
 * <pre>
 *   ReplicaSide ── 내 마스터를 따라감: REPLICAOF, PSYNC, RDB 로드, 스트림 실행
 *        │  받은 스트림 원본 중계, 마스터 바뀌면 하위 끊기
 *        ▼
 *   MasterSide ─── 내 레플리카들: SYNC/PSYNC 응답, RDB 전송, 공유 버퍼·백로그, 타임아웃
 *
 *   공유 - ReplicationIds (replid·replid2), ReplicationEvents (대시보드 타임라인)
 * </pre>
 *
 * <p>실행 스레드 전용 - 소켓 쓰기만 레플리카별 쓰기 스레드, 마스터 링크 읽기만 링크 스레드
 */
public final class Replicator implements Replication {

    /** CONFIG_RUN_ID_SIZE */
    static final int ID_SIZE = 40;
    /** RDB_EOF_MARK_SIZE */
    static final int EOF_MARK_SIZE = 40;
    /** NET_HOST_STR_LEN */
    private static final int HOST_STR_LEN = 256;

    /**
     * 복제 설정 - redis.conf 이름 그대로
     *
     * @param disklessSync            repl-diskless-sync - RDB 를 파일 없이 소켓으로
     * @param disklessSyncDelay       repl-diskless-sync-delay - 다른 레플리카를 기다리는 초
     * @param disklessSyncMaxReplicas repl-diskless-sync-max-replicas - 이만큼 모이면 지연 없이 시작, 0 은 끔
     * @param backlogSize             repl-backlog-size
     * @param backlogTtl              repl-backlog-ttl - 레플리카 없이 이만큼 지나면 백로그 해제, 0 은 안 함
     * @param pingPeriod              repl-ping-replica-period - 스트림에 PING 넣는 주기 (초)
     * @param timeout                 repl-timeout
     * @param outputHardLimit         client-output-buffer-limit replica 의 hard
     * @param outputSoftLimit         같은 설정의 soft
     * @param outputSoftSeconds       soft 를 넘긴 채 버티는 초
     * @param replicaReadOnly         replica-read-only - 레플리카일 때 쓰기 명령 거부
     * @param ignoreDiskWriteErrors   replica-ignore-disk-write-errors - 디스크 오류 중 마스터 쓰기 명령을 받으면 no 는 종료, yes 는 경고 후 실행
     */
    public record Config(boolean disklessSync, long disklessSyncDelay, long disklessSyncMaxReplicas,
                         long backlogSize, long backlogTtl, long pingPeriod, long timeout,
                         long outputHardLimit, long outputSoftLimit, long outputSoftSeconds,
                         boolean replicaReadOnly, boolean ignoreDiskWriteErrors) {

        /** CONFIG_REPL_BACKLOG_MIN_SIZE */
        public static final long MIN_BACKLOG_SIZE = 16 * 1024;

        public Config {
            backlogSize = Math.max(backlogSize, MIN_BACKLOG_SIZE);
        }

        public Config(boolean disklessSync, long disklessSyncDelay, long disklessSyncMaxReplicas,
                      long backlogSize, long backlogTtl, long pingPeriod, long timeout,
                      long outputHardLimit, long outputSoftLimit, long outputSoftSeconds) {
            this(disklessSync, disklessSyncDelay, disklessSyncMaxReplicas, backlogSize, backlogTtl, pingPeriod,
                    timeout, outputHardLimit, outputSoftLimit, outputSoftSeconds, true, false);
        }

        public static Config defaults() {
            return new Config(true, 5, 0, 1024 * 1024, 3600, 10, 60,
                    256L * 1024 * 1024, 64L * 1024 * 1024, 60);
        }
    }

    /** 다른 백그라운드 작업 - AOF 재작성, 디스크 BGSAVE (Persistence 가 구현) */
    public interface Children {
        /** AOF 재작성 또는 디스크 BGSAVE 진행 중 */
        boolean active();

        /** child_type == RDB, rdb_child_type == DISK */
        boolean diskBgsaveActive();

        /** rdbSaveBackground - 복제용 디스크 BGSAVE 시작, 실패면 false */
        boolean startDiskBgsave();

        /** server.rdb_filename */
        Path rdbFile();

        /** server.saveparamslen == 0 - save 규칙 없음 */
        boolean saveRulesEmpty();

        /** killRDBChild - 디스크 BGSAVE 중단 */
        void killDiskBgsave();
    }

    /** 레플리카가 마스터 스트림을 실행할 때 서버에 부탁하는 일 - CommandLoop 가 구현 */
    public interface ReplicaHost {
        /** 마스터 클라이언트로 call() - 응답은 버려짐, 전파는 AOF 만 */
        RespValue executeFromMaster(Client master, List<byte[]> argv);

        /** 실행 단위 시작·끝 - 끝에서 모은 전파를 한꺼번에 (EXEC 면 MULTI/EXEC 로) */
        void beginUnit();

        void endUnit();

        /**
         * readSyncBulkPayload 의 디스크 로드 - AOF 멈춤, emptyData, dump.rdb 로 이름 바꿔 로드
         *
         * @return 실패 사유, 성공이면 null
         */
        String loadFromMaster(Path received);

        /** restartAOFAfterSYNC */
        void afterSync();

        /** REPLCONF ACK 의 FACK - AOF 꺼져 있으면 -1 */
        long fsyncedReploff();

        /** 이 서버 포트 - REPLCONF listening-port */
        int listeningPort();
    }

    private final Config config;
    /** server.unixtime */
    private final LongSupplier clock;
    private final ReplicationIds ids = new ReplicationIds();
    private final MasterSide masterSide;
    private final ReplicaSide replicaSide;
    private final ReplicationBuffer buffer;

    public Replicator(Config config, Keyspace keyspace, Children children, Consumer<Runnable> executor,
                      LongSupplier clock) {
        this.config = config;
        this.clock = clock;
        // 두 역할이 서로를 봄 - 마스터 쪽은 레플리카 여부·RDB 복제 정보만 늦게 읽음
        this.masterSide = new MasterSide(config, keyspace, children, executor, clock, ids,
                this::isReplica, this::saveInfo);
        this.replicaSide = new ReplicaSide(config, keyspace, children, executor, clock, ids, masterSide);
        this.buffer = masterSide.buffer();
        // initServer - 기동마다 새 ID
        ids.change();
        ids.clearSecond();
    }

    public Config config() {
        return config;
    }

    public String replid() {
        return ids.replid();
    }

    public long masterReplOffset() {
        return buffer.masterReplOffset();
    }

    /** shouldPropagate 의 복제 쪽 - 최상위 마스터이고 백로그나 레플리카가 있음 */
    public boolean propagating() {
        return !replicaSide.following() && (buffer.hasBacklog() || masterSide.hasSlaves());
    }

    /**
     * replicationFeedSlaves - 명령 하나를 RESP 배열로 스트림에 추가
     * 레플리카는 마스터 스트림 원본을 그대로 중계 - 같은 ID·오프셋 유지
     *
     * @param dbid -1 이면 SELECT 안 붙임 (MULTI, EXEC, PING)
     */
    public void feed(int dbid, List<byte[]> argv) {
        if (replicaSide.following()) {
            return;
        }
        masterSide.feed(dbid, argv);
    }

    /**
     * rdbPopulateSaveInfo - 백로그 있는 마스터, 또는 마스터(캐시 포함)가 있는 레플리카, 아니면 null
     * 레플리카의 스트림 DB 는 마스터 클라이언트가 선택한 DB - 여기선 DB 0 하나
     */
    public RdbWriter.ReplInfo saveInfo() {
        if (!replicaSide.following() && buffer.hasBacklog()) {
            return new RdbWriter.ReplInfo(masterSide.streamDb(), ids.replid(), buffer.masterReplOffset());
        }
        if (replicaSide.hasMaster()) {
            return new RdbWriter.ReplInfo(0, ids.replid(), buffer.masterReplOffset());
        }
        return null;
    }

    // ---------------------------------------------------------------- 명령

    @Override
    public RespValue replconf(Client client, List<byte[]> args) {
        // 옵션-값 쌍 - 이름 포함 인자 수가 홀수
        if ((args.size() + 1) % 2 == 0) {
            return Errors.syntaxError();
        }
        for (int i = 0; i < args.size(); i += 2) {
            String option = text(args.get(i));
            byte[] value = args.get(i + 1);
            if (option.equalsIgnoreCase("listening-port")) {
                OptionalLong port = Numbers.parseLong(value);
                if (port.isEmpty()) {
                    return Errors.notAnInteger();
                }
                client.listeningPort(port.getAsLong());
            } else if (option.equalsIgnoreCase("ip-address")) {
                if (value.length >= HOST_STR_LEN) {
                    return new RespValue.Err("ERR REPLCONF ip-address provided by replica instance is too long: "
                            + value.length + " bytes");
                }
                client.announcedIp(text(value));
            } else if (option.equalsIgnoreCase("capa")) {
                // 모르는 능력은 무시
                String capa = text(value);
                if (capa.equalsIgnoreCase("eof")) {
                    client.addReplicaCapa(Client.CAPA_EOF);
                } else if (capa.equalsIgnoreCase("psync2")) {
                    client.addReplicaCapa(Client.CAPA_PSYNC2);
                }
            } else if (option.equalsIgnoreCase("ack")) {
                return masterSide.ack(client, args, i);
            } else if (option.equalsIgnoreCase("getack")) {
                replicaSide.getack();
                return RespValue.NO_REPLY;
            } else if (option.equalsIgnoreCase("rdb-only")) {
                OptionalLong flag = Numbers.parseLong(value);
                if (flag.isEmpty()) {
                    return Errors.notAnInteger();
                }
                if (flag.getAsLong() < 0 || flag.getAsLong() > 1) {
                    return new RespValue.Err("ERR value is out of range, value must between 0 and 1");
                }
                client.rdbOnly(flag.getAsLong() == 1);
            } else if (option.equalsIgnoreCase("rdb-filter-only")) {
                List<byte[]> filters = RespReader.splitArgs(value, value.length);
                if (filters == null) {
                    return new RespValue.Err("ERR Missing rdb-filter-only values");
                }
                // 기본은 전부 빼고, 적힌 것만 넣음
                int req = client.replicaReq() | Client.REQ_RDB_EXCLUDE_DATA | Client.REQ_RDB_EXCLUDE_FUNCTIONS;
                for (byte[] filter : filters) {
                    if (text(filter).equalsIgnoreCase("functions")) {
                        req &= ~Client.REQ_RDB_EXCLUDE_FUNCTIONS;
                    } else {
                        client.replicaReq(req);
                        return new RespValue.Err("ERR Unsupported rdb-filter-only option: " + text(filter));
                    }
                }
                client.replicaReq(req);
            } else {
                return new RespValue.Err("ERR Unrecognized REPLCONF option: " + option);
            }
        }
        return RespValue.OK;
    }

    /** syncCommand - 레플리카 쪽 확인(페일오버·마스터 링크) 뒤 마스터 쪽으로 */
    @Override
    public RespValue sync(Client client, List<byte[]> argv) {
        // 이미 레플리카면 무시
        if (client.isReplica()) {
            return RespValue.NO_REPLY;
        }
        boolean psync = text(argv.get(0)).equalsIgnoreCase("psync");
        if (argv.size() > 3 && psync && text(argv.get(3)).equalsIgnoreCase("failover")) {
            RespValue refused = replicaSide.failover(text(argv.get(1)));
            if (refused != null) {
                return refused;
            }
        }
        // 마스터와 끊긴 레플리카는 하위 레플리카에 줄 데이터가 없음
        if (replicaSide.following() && !replicaSide.connected()) {
            return new RespValue.Err("NOMASTERLINK Can't SYNC while not connected with my master");
        }
        return masterSide.sync(client, argv);
    }

    @Override
    public RespValue role() {
        return replicaSide.following() ? replicaSide.role() : masterSide.role();
    }

    @Override
    public RespValue replicaof(Client client, List<byte[]> args) {
        return replicaSide.replicaof(client, args);
    }

    // ---------------------------------------------------------------- 서버가 부르는 것

    public void host(ReplicaHost host) {
        replicaSide.host(host);
    }

    /** server.masterhost != NULL */
    public boolean isReplica() {
        return replicaSide.following();
    }

    /** 레플리카에 쓰기 거부 - replica-read-only 이고 마스터가 보낸 게 아닐 때 */
    public boolean deniesWrite(Client client) {
        return replicaSide.deniesWrite(client);
    }

    /** 기동 시 replicaof 설정 - 저장된 RDB 의 복제 정보로 PSYNC 이어 받기 시도 */
    public void startAsReplica(String hostName, int port, RdbLoader.Result loaded) {
        replicaSide.startAsReplica(hostName, port, loaded);
    }

    /** 기동 시 마스터로 RDB 를 읽은 뒤 - 저장된 복제 ID 를 두 번째 ID 로 */
    public void afterMasterLoad(RdbLoader.Result loaded, List<byte[]> expiredKeys) {
        masterSide.afterMasterLoad(loaded, expiredKeys);
    }

    /** 디스크리스 전송 중 - hasActiveChildProcess 에 포함 */
    public boolean socketChildActive() {
        return masterSide.socketChildActive();
    }

    /** finishShutdown 의 killRDBChild (소켓 대상) - 진행 중 디스크리스 전송 중단 */
    public void killSocketTransfer() {
        masterSide.killSocketTransfer();
    }

    /** checkChildrenDone 의 소켓 쪽 - 디스크리스 전송이 끝났으면 결과 판정 */
    public void checkSocketChildDone() {
        masterSide.checkSocketChildDone();
    }

    /** updateSlavesWaitingBgsave - BGSAVE 가 끝남 */
    public void backgroundSaveDone(boolean ok, boolean socket) {
        masterSide.backgroundSaveDone(ok, socket);
    }

    /** isReadyToShutdown - 모든 레플리카가 지금 오프셋까지 ACK (레플리카 없으면 바로) */
    public boolean readyToShutdown() {
        return masterSide.readyToShutdown();
    }

    /** sendGetackToReplicas - 스트림에 REPLCONF GETACK * (오프셋도 늘어남) */
    public void sendGetack() {
        feed(-1, List.of(ascii("REPLCONF"), ascii("GETACK"), ascii("*")));
    }

    /** finishShutdown 앞부분 - 뒤처진 레플리카와 동기화된 수 기록 */
    public void logReplicasAtShutdown() {
        masterSide.logReplicasAtShutdown();
    }

    /** beforeSleep 의 handleClientsWithPendingWrites - 레플리카 몫 */
    public void beforeSleep() {
        masterSide.beforeSleep();
    }

    /** replicationCron - 1초마다, 레플리카 부분(타임아웃·재접속·ACK) 먼저 */
    public void cron() {
        long now = clock.getAsLong();
        replicaSide.cron(now);
        masterSide.cron(now);
    }

    /** 연결이 끊김 - 커넥션 스레드가 알림 */
    public void clientClosed(Client client) {
        masterSide.clientClosed(client);
    }

    /** 레플리카가 보낸 빈 줄 - ACK 시각 갱신 */
    public void replicaNewline(Client client) {
        masterSide.replicaNewline(client);
    }

    /** 레플리카 연결로 온 명령이 응답을 만들었음 - 끊음 */
    public void replicaGeneratedReply(Client client, String command) {
        masterSide.replicaGeneratedReply(client, command);
    }

    /** 서버 종료 */
    public void close() {
        masterSide.close();
        replicaSide.close();
    }

    // ---------------------------------------------------------------- 대시보드·테스트용

    /** 대시보드용 - 실행 스레드에서 */
    public ReplicationSnapshot view() {
        long now = clock.getAsLong();
        return new ReplicationSnapshot(replicaSide.following() ? "replica" : "master", ids.replid(), ids.replid2(),
                ids.secondReplidOffset(), buffer.masterReplOffset(), buffer.hasBacklog(), config.backlogSize(),
                buffer.hasBacklog() ? buffer.backlogOffset() : 0, buffer.histlen(), buffer.blockCount(),
                buffer.memory(), masterSide.socketChildActive(), masterSide.replicaViews(now),
                replicaSide.view(now), masterSide.syncFull(), masterSide.syncPartialOk(),
                masterSide.syncPartialErr(), masterSide.events().list());
    }

    public int replicaCount() {
        return masterSide.replicaCount();
    }

    public long backlogHistlen() {
        return buffer.histlen();
    }

    public long backlogFirstByteOffset() {
        return buffer.backlogOffset();
    }

    public boolean hasBacklog() {
        return buffer.hasBacklog();
    }

    public long syncFull() {
        return masterSide.syncFull();
    }

    public long syncPartialOk() {
        return masterSide.syncPartialOk();
    }

    public long syncPartialErr() {
        return masterSide.syncPartialErr();
    }
}

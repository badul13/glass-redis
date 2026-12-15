package glassredis;

import glassredis.command.CommandRegistry;
import glassredis.observe.DashboardServer;
import glassredis.observe.EventHub;
import glassredis.persistence.AofLoader;
import glassredis.persistence.AppendOnlyLog;
import glassredis.persistence.RdbLoader;
import glassredis.persistence.Snapshot;
import glassredis.server.RedisServer;

import java.io.IOException;
import java.security.Security;
import java.util.List;

public final class Main {

    public static void main(String[] args) throws Exception {
        Options options;
        try {
            options = Options.parse(args);
        } catch (Options.ConfigError e) {
            System.err.println(e.report());
            System.exit(1);
            return;
        }
        if (options.help) {
            printUsage();
            return;
        }
        if (options.port == 0) {
            System.err.println("[glass-redis] Configured to not listen anywhere, exiting.");
            System.exit(1);
        }
        // 호스트 이름은 접속할 때마다 새로 조회 (getaddrinfo) - JVM 기본은 30초 기억, 마스터 주소가 바뀌면 늦게 따라감
        Security.setProperty("networkaddress.cache.ttl", "0");
        Security.setProperty("networkaddress.cache.negative.ttl", "0");

        CommandRegistry registry = CommandRegistry.withBuiltins();

        // 구독자 없으면 이벤트 생성 생략
        EventHub events = new EventHub();

        AppendOnlyLog aof = new AppendOnlyLog(options.aof(), events);
        Snapshot snapshot = new Snapshot(options.rdb(), events);
        RedisServer server = new RedisServer(options.bind, options.port, registry, events, aof, snapshot,
                options.replication());
        if (options.masterHost != null) {
            server.replicaOf(options.masterHost, options.masterPort);
        }
        server.shutdownTimeout(options.shutdownTimeout);
        server.start();
        installSignalHandlers(server);
        reportAof(aof);
        reportRdb(snapshot);

        System.out.printf("[glass-redis] %s:%d 에서 대기 중입니다. 지원 명령 %d개: %s%n",
                options.bind, server.port(), registry.size(), registry.names());
        System.out.printf("[glass-redis] 접속: redis-cli -p %d   (또는 telnet %s %d)%n",
                server.port(), options.bind, server.port());

        DashboardServer dashboardServer = options.dashboard
                ? startDashboard(options.dashboardBind, options.dashboardPort, events, server) : null;

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (dashboardServer != null) {
                dashboardServer.close();
            }
            server.shutdown();
        }));
        server.awaitStop();
    }

    /**
     * SIGINT·SIGTERM 을 직접 처리 - Redis 처럼 플래그만 세우고 종료는 cron, 저장 실패면 계속 돎
     * JVM 기본 처리(바로 종료 훅)였다면 실패해도 내려감
     * 종료 진행 중 두 번째 SIGINT - 저장 없이 즉시 (exit 1, 종료 훅도 건너뜀)
     */
    @SuppressWarnings("removal")
    private static void installSignalHandlers(RedisServer server) {
        for (String name : List.of("INT", "TERM")) {
            try {
                sun.misc.Signal.handle(new sun.misc.Signal(name), signal -> {
                    if (server.requestShutdown(name.equals("INT"))) {
                        Runtime.getRuntime().halt(1);
                    }
                });
            } catch (IllegalArgumentException unsupported) {
                // 이 OS 에 없는 신호 - JVM 기본 처리(종료 훅)
            }
        }
    }

    /** 대시보드 기동 실패 시 서버 유지 - 경고만 출력 */
    private static DashboardServer startDashboard(String bind, int port, EventHub events, RedisServer server) {
        DashboardServer dashboard = new DashboardServer(bind, port, events, server::keyspaceSnapshot,
                server::sortedSetSnapshot).withAof(server::aofSnapshot).withRdb(server::rdbSnapshot)
                .withReplication(server::replicationSnapshot);
        try {
            dashboard.start();
            System.out.printf("[glass-redis] 대시보드: http://%s:%d%n", bind, dashboard.port());
            return dashboard;
        } catch (IOException e) {
            System.err.printf("[glass-redis] 대시보드를 %d 포트에 띄우지 못했습니다(서버는 그대로 돕니다): %s%n",
                    port, e.getMessage());
            return null;
        }
    }

    /** 기동 시 RDB 복구 결과 - AOF 로 복구했으면 생략 */
    private static void reportRdb(Snapshot snapshot) {
        RdbLoader.Result loaded = snapshot.loadResult();
        if (loaded == null) {
            return; // AOF 로 복구
        }
        if (loaded.status() == RdbLoader.Status.OK) {
            System.out.printf("[glass-redis] RDB 에서 키 %d개를 복구했습니다 (만료로 버린 키 %d개, %d바이트, %dms, redis-ver %s)%n",
                    loaded.keys(), loaded.expired(), loaded.bytes(), loaded.elapsedMillis(), loaded.createdBy());
        } else {
            System.out.println("[glass-redis] RDB 파일이 없어 빈 데이터로 시작합니다");
        }
        StringBuilder save = new StringBuilder();
        snapshot.config().saveParams().forEach(p -> save.append(save.isEmpty() ? "" : " ")
                .append(p.seconds()).append(' ').append(p.changes()));
        System.out.printf("[glass-redis] RDB: %s (save \"%s\")%n", snapshot.file().toAbsolutePath().normalize(), save);
    }

    /** 기동 시 복구 결과 - Redis 로그처럼 */
    private static void reportAof(AppendOnlyLog aof) {
        if (!aof.enabled()) {
            return;
        }
        AofLoader.Result loaded = aof.loadResult();
        switch (loaded.status()) {
            case OK, TRUNCATED -> System.out.printf(
                    "[glass-redis] AOF 에서 복구했습니다 - RDB base 키 %d개, 명령 %d개 재실행 (%d바이트, %dms)%s%n",
                    loaded.rdbKeys(), loaded.commands(), loaded.bytes(), loaded.elapsedMillis(),
                    loaded.truncatedFile() == null ? "" : " - " + loaded.truncatedFile() + " 끝부분 잘라냄");
            case EMPTY, NOT_EXIST -> System.out.println("[glass-redis] AOF 가 비어 있어 빈 데이터로 시작합니다");
            case FAILED -> {
                // start() 에서 예외 - 도달 불가
            }
        }
        System.out.printf("[glass-redis] AOF: %s (appendfsync %s)%n", aof.directory().toAbsolutePath().normalize(),
                aof.config().fsync().configName());
    }

    private static void printUsage() {
        System.out.println("""
                사용법: glass-redis [옵션]

                  --port, -p <번호>      리슨 포트 (기본 6380)
                  --bind, -b <주소>      리슨 주소 (기본 127.0.0.1, 도커에서 붙으려면 0.0.0.0)
                  --dashboard-bind <주소>  대시보드 리슨 주소 (기본 127.0.0.1, --bind 와 별개)
                  --dashboard-port <번호>  대시보드 포트 (기본 8080)
                  --no-dashboard         대시보드를 띄우지 않는다
                  --appendonly yes|no    AOF 기록·복구 (기본 no)
                  --dir <폴더>           AOF 폴더(appendonlydir)와 RDB 파일을 둘 곳, 있는 폴더만 (기본 현재 폴더)
                  --dbfilename <이름>    RDB 파일 이름 (기본 dump.rdb) - AOF 꺼져 있으면 기동 시 여기서 복구
                  --save "<초> <횟수> ..."  이 시간 안에 이만큼 바뀌면 BGSAVE (기본 "3600 1 300 100 60 10000", ""는 끔)
                                         규칙이 있으면 종료(Ctrl+C) 때도 저장
                  --stop-writes-on-bgsave-error yes|no  BGSAVE 실패 시 쓰기 명령 거부 (기본 yes)
                  --appendfsync <정책>   always | everysec | no (기본 everysec)
                  --auto-aof-rewrite-percentage <%>  마지막 재작성 대비 이만큼 커지면 자동 재작성 (기본 100, 0은 끔)
                  --auto-aof-rewrite-min-size <크기>  이보다 작으면 자동 재작성 안 함 (기본 64mb)
                  --aof-use-rdb-preamble yes|no  재작성 base 를 RDB 형식으로 (기본 yes, no 면 명령 나열)
                  --repl-diskless-sync yes|no  레플리카에 RDB 를 파일 없이 소켓으로 (기본 yes)
                  --repl-diskless-sync-delay <초>  디스크리스 전송 전 다른 레플리카를 기다림 (기본 5)
                  --repl-backlog-size <크기>  끊긴 레플리카가 이어 받을 백로그 (기본 1mb)
                  --repl-backlog-ttl <초>  레플리카 없이 이만큼 지나면 백로그 해제 (기본 3600, 0은 안 함)
                  --repl-ping-replica-period <초>  복제 스트림에 PING 넣는 주기 (기본 10)
                  --shutdown-timeout <초>  종료 때 뒤처진 레플리카 대기 한도 (기본 10, 0 은 안 기다림)
                  --repl-timeout <초>    레플리카 응답 없을 때 끊는 시간 (기본 60)
                  --client-output-buffer-limit "replica <hard> <soft> <초>"  레플리카 출력 버퍼 한도 (기본 256mb 64mb 60)
                  --replicaof <host> <port>  기동하면 이 마스터의 레플리카로 (REPLICAOF 명령과 같음)
                  --replica-read-only yes|no  레플리카일 때 쓰기 명령 거부 (기본 yes)
                  --replica-ignore-disk-write-errors yes|no  디스크 오류 중 마스터 쓰기 명령 - no 는 종료, yes 는 경고 후 실행 (기본 no)
                  --help, -h             이 도움말
                """);
    }
}

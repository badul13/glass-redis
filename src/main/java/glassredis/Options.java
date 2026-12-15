package glassredis;

import glassredis.command.Numbers;
import glassredis.observe.DashboardServer;
import glassredis.persistence.AppendOnlyLog;
import glassredis.persistence.Snapshot;
import glassredis.replication.Replicator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;

/**
 * 명령줄 옵션 - Redis 처럼 옵션 하나를 설정 파일 한 줄로 바꿔 차례로 적용 (main, loadServerConfigFromString)
 * 허용 범위·에러 문구는 config.c 그대로
 */
final class Options {

    /** 설정 오류 - 기동 거부, 종료 코드 1 */
    static final class ConfigError extends RuntimeException {
        private final int line;
        private final String text;

        ConfigError(int line, String text, String message) {
            super(message);
            this.line = line;
            this.text = text;
        }

        /** loaderr - 줄 번호는 빈 설정 파일 뒤에 옵션을 이어 붙인 기준이라 2부터 */
        String report() {
            return "\n*** FATAL CONFIG FILE ERROR (glass-redis) ***\nReading the configuration file, at line " + line
                    + "\n>>> '" + text + "'\n" + getMessage();
        }
    }

    /** 설정 한 줄 - words 첫 칸은 이름, text 는 에러에 보여 줄 원문 */
    private record Line(List<String> words, StringBuilder text) {
    }

    /** 6380 - 로컬 Redis 6379와 충돌 회피 */
    int port = 6380;
    /** 루프백 - 방화벽 팝업 회피, 도커 접속 시에만 --bind 0.0.0.0 */
    String bind = "127.0.0.1";
    /** 대시보드는 인증 없음 - 서버를 0.0.0.0 으로 열어도 따로 지정해야 외부 공개 */
    String dashboardBind = "127.0.0.1";
    int dashboardPort = DashboardServer.DEFAULT_PORT;
    boolean dashboard = true;
    /** shutdown-timeout - 종료 때 뒤처진 레플리카 대기 한도 (초) */
    long shutdownTimeout = 10;
    boolean help;

    private Path dir = Path.of(".");
    private final AppendOnlyLog.Config aofDefaults = AppendOnlyLog.Config.defaults(dir);
    private boolean appendOnly = aofDefaults.enabled();
    private AppendOnlyLog.FsyncPolicy fsync = aofDefaults.fsync();
    private int rewritePercentage = aofDefaults.rewritePercentage();
    private long rewriteMinSize = aofDefaults.rewriteMinSize();
    private boolean rdbPreamble = aofDefaults.rdbPreamble();

    private final Snapshot.Config rdbDefaults = Snapshot.Config.defaults(dir);
    private String dbFilename = rdbDefaults.filename();
    private List<Snapshot.SaveParam> saveParams = rdbDefaults.saveParams();
    /** 첫 save 는 기본값을 지우고, 이후 save 는 이어 붙임 (save_loaded) */
    private boolean saveLoaded;
    private boolean stopWritesOnBgsaveError = rdbDefaults.stopWritesOnBgsaveError();

    private final Replicator.Config replDefaults = Replicator.Config.defaults();
    private boolean disklessSync = replDefaults.disklessSync();
    private long disklessSyncDelay = replDefaults.disklessSyncDelay();
    private long backlogSize = replDefaults.backlogSize();
    private long backlogTtl = replDefaults.backlogTtl();
    private long pingPeriod = replDefaults.pingPeriod();
    private long replTimeout = replDefaults.timeout();
    private long outputHardLimit = replDefaults.outputHardLimit();
    private long outputSoftLimit = replDefaults.outputSoftLimit();
    private long outputSoftSeconds = replDefaults.outputSoftSeconds();
    private boolean replicaReadOnly = replDefaults.replicaReadOnly();
    private boolean ignoreDiskWriteErrors = replDefaults.ignoreDiskWriteErrors();
    /** null 이면 마스터로 기동 */
    String masterHost;
    int masterPort;

    private Options() {
    }

    /** @throws ConfigError 모르는 옵션·잘못된 값 */
    static Options parse(String... args) {
        Options options = new Options();
        List<Line> lines = lines(args);
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            try {
                options.apply(line.words().get(0).toLowerCase(Locale.ROOT),
                        line.words().subList(1, line.words().size()));
            } catch (IllegalArgumentException e) {
                throw new ConfigError(i + 2, line.text().toString().strip(), e.getMessage());
            }
        }
        return options;
    }

    AppendOnlyLog.Config aof() {
        return new AppendOnlyLog.Config(dir, appendOnly, fsync, rewritePercentage, rewriteMinSize, rdbPreamble);
    }

    Snapshot.Config rdb() {
        return new Snapshot.Config(dir, dbFilename, saveParams, stopWritesOnBgsaveError);
    }

    Replicator.Config replication() {
        return new Replicator.Config(disklessSync, disklessSyncDelay, replDefaults.disklessSyncMaxReplicas(),
                backlogSize, backlogTtl, pingPeriod, replTimeout, outputHardLimit, outputSoftLimit, outputSoftSeconds,
                replicaReadOnly, ignoreDiskWriteErrors);
    }

    /**
     * 인자 → 설정 줄 - "--이름" 뒤로 다음 "--" 전까지가 값
     * 이름 바로 다음 인자는 "--" 로 시작해도 값 (handled_last_config_arg)
     * 값 없는 --save 는 save "" 로, --no-dashboard·--help 는 값 없는 옵션
     */
    private static List<Line> lines(String[] args) {
        List<Line> lines = new ArrayList<>();
        boolean hasValue = true;
        for (int i = 0; i < args.length; i++) {
            String arg = switch (args[i]) {
                case "-p" -> "--port";
                case "-b" -> "--bind";
                case "-h" -> "--help";
                default -> args[i];
            };
            if (hasValue && arg.startsWith("--")) {
                String name = arg.substring(2);
                // "--port 6380" 을 한 인자로 준 경우도 나눔
                Line line = new Line(new ArrayList<>(List.of(name.strip().split("\\s+"))), new StringBuilder(name));
                lines.add(line);
                hasValue = line.words().size() > 1 || name.equals("no-dashboard") || name.equals("help");
                boolean last = i == args.length - 1;
                if (name.equalsIgnoreCase("save") && (last || args[i + 1].startsWith("--"))) {
                    line.words().add("");
                    line.text().append(" \"\"");
                    hasValue = true;
                }
            } else {
                if (lines.isEmpty()) {
                    lines.add(new Line(new ArrayList<>(), new StringBuilder()));
                }
                Line line = lines.get(lines.size() - 1);
                line.words().add(args[i]);
                line.text().append(' ').append(repr(args[i]));
                hasValue = true;
            }
        }
        return lines;
    }

    private void apply(String name, List<String> values) {
        switch (name) {
            case "port" -> port = (int) integer(one(values), 0, 65535);
            case "bind" -> bind = one(values);
            case "dashboard-bind" -> dashboardBind = one(values);
            case "dashboard-port" -> dashboardPort = (int) integer(one(values), 0, 65535);
            case "no-dashboard" -> {
                none(values);
                dashboard = false;
            }
            case "help" -> {
                none(values);
                help = true;
            }
            case "shutdown-timeout" -> shutdownTimeout = integer(one(values), 0, Integer.MAX_VALUE);
            case "dir" -> dir = chdir(dir, one(values));
            case "appendonly" -> appendOnly = yesNo(one(values));
            case "appendfsync" -> fsync = fsyncPolicy(one(values));
            case "auto-aof-rewrite-percentage" ->
                    rewritePercentage = (int) integer(one(values), 0, Integer.MAX_VALUE);
            case "auto-aof-rewrite-min-size" -> rewriteMinSize = memory(one(values), 0);
            case "aof-use-rdb-preamble" -> rdbPreamble = yesNo(one(values));
            case "dbfilename" -> dbFilename = baseName(one(values));
            case "save" -> save(split(values));
            case "stop-writes-on-bgsave-error" -> stopWritesOnBgsaveError = yesNo(one(values));
            case "repl-diskless-sync" -> disklessSync = yesNo(one(values));
            case "repl-diskless-sync-delay" -> disklessSyncDelay = integer(one(values), 0, Integer.MAX_VALUE);
            case "repl-backlog-size" -> backlogSize = memory(one(values), 1);
            case "repl-backlog-ttl" -> backlogTtl = integer(one(values), 0, Long.MAX_VALUE);
            case "repl-ping-replica-period", "repl-ping-slave-period" ->
                    pingPeriod = integer(one(values), 1, Integer.MAX_VALUE);
            case "repl-timeout" -> replTimeout = integer(one(values), 1, Integer.MAX_VALUE);
            case "client-output-buffer-limit" -> outputBufferLimit(split(values));
            case "replicaof", "slaveof" -> replicaOf(split(values));
            case "replica-read-only", "slave-read-only" -> replicaReadOnly = yesNo(one(values));
            case "replica-ignore-disk-write-errors" -> ignoreDiskWriteErrors = yesNo(one(values));
            default -> throw new IllegalArgumentException("Bad directive or wrong number of arguments");
        }
    }

    private static String one(List<String> values) {
        if (values.size() != 1) {
            throw new IllegalArgumentException("wrong number of arguments");
        }
        return values.get(0);
    }

    private static void none(List<String> values) {
        if (!values.isEmpty()) {
            throw new IllegalArgumentException("wrong number of arguments");
        }
    }

    /** MULTI_ARG_CONFIG - 값이 하나면 공백으로 나눔, 빈 값은 그대로 */
    private static List<String> split(List<String> values) {
        return values.size() == 1 && !values.get(0).isBlank()
                ? List.of(values.get(0).strip().split("\\s+")) : values;
    }

    private static boolean yesNo(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "yes" -> true;
            case "no" -> false;
            default -> throw new IllegalArgumentException("argument must be 'yes' or 'no'");
        };
    }

    private static AppendOnlyLog.FsyncPolicy fsyncPolicy(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "always" -> AppendOnlyLog.FsyncPolicy.ALWAYS;
            case "everysec" -> AppendOnlyLog.FsyncPolicy.EVERYSEC;
            case "no" -> AppendOnlyLog.FsyncPolicy.NO;
            default -> throw new IllegalArgumentException(
                    "argument(s) must be one of the following: everysec, always, no");
        };
    }

    /** numericParseString + numericBoundaryCheck - 정수 설정 */
    private static long integer(String value, long min, long max) {
        OptionalLong parsed = Numbers.parseLong(value.getBytes(StandardCharsets.UTF_8));
        if (parsed.isEmpty()) {
            throw new IllegalArgumentException("argument couldn't be parsed into an integer");
        }
        return bounded(parsed.getAsLong(), min, max);
    }

    private static long bounded(long value, long min, long max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException("argument must be between " + min + " and " + max + " inclusive");
        }
        return value;
    }

    /** 메모리 설정 - 최댓값은 모두 LLONG_MAX */
    private static long memory(String value, long min) {
        OptionalLong bytes = memtoull(value);
        if (bytes.isEmpty()) {
            throw new IllegalArgumentException("argument must be a memory value");
        }
        return bounded(bytes.getAsLong(), min, Long.MAX_VALUE);
    }

    /** memtoull - 1k=1000, 1kb=1024, m·mb, g·gb, 부호 없는 64비트라 LLONG_MAX 를 넘으면 음수 */
    private static OptionalLong memtoull(String value) {
        int digits = 0;
        while (digits < value.length() && value.charAt(digits) >= '0' && value.charAt(digits) <= '9') {
            digits++;
        }
        long unit = switch (value.substring(digits).toLowerCase(Locale.ROOT)) {
            case "", "b" -> 1L;
            case "k" -> 1000L;
            case "kb" -> 1024L;
            case "m" -> 1000L * 1000;
            case "mb" -> 1024L * 1024;
            case "g" -> 1000L * 1000 * 1000;
            case "gb" -> 1024L * 1024 * 1024;
            default -> 0L;
        };
        if (unit == 0) {
            return OptionalLong.empty();
        }
        if (digits == 0) {
            return OptionalLong.of(0);
        }
        try {
            return OptionalLong.of(Long.parseUnsignedLong(value.substring(0, digits)) * unit);
        } catch (NumberFormatException overflow) {
            return OptionalLong.of(-unit); // strtoull 의 ULLONG_MAX × 단위
        }
    }

    /** setConfigDirOption - chdir 처럼 이미 있는 폴더만, 상대 경로는 앞선 dir 기준 */
    private static Path chdir(Path current, String value) {
        Path next;
        try {
            next = current.resolve(value);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("No such file or directory");
        }
        if (value.isEmpty() || !Files.exists(next)) {
            throw new IllegalArgumentException("No such file or directory");
        }
        if (!Files.isDirectory(next)) {
            throw new IllegalArgumentException("Not a directory");
        }
        if (!Files.isExecutable(next)) {
            throw new IllegalArgumentException("Permission denied");
        }
        return next;
    }

    /** isValidDBfilename */
    private static String baseName(String value) {
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("dbfilename can't be a path, just a filename");
        }
        return value;
    }

    /** setConfigSaveOption - save "" 는 앞서 준 규칙까지 모두 지움 */
    private void save(List<String> values) {
        List<Snapshot.SaveParam> parsed = Snapshot.Config.parseSave(values);
        List<Snapshot.SaveParam> merged = new ArrayList<>();
        if (saveLoaded && !parsed.isEmpty()) {
            merged.addAll(saveParams);
        }
        merged.addAll(parsed);
        saveParams = merged;
        saveLoaded = true;
    }

    /**
     * updateClientOutputBufferLimit - "replica <hard> <soft> <초>", slave 도 같은 뜻
     * normal·pubsub 클래스는 이 서버에 한도 기능이 없어 거부 (Redis 는 받음)
     */
    private void outputBufferLimit(List<String> values) {
        if (values.size() % 4 != 0) {
            throw new IllegalArgumentException("Wrong number of arguments in buffer limit configuration.");
        }
        for (int i = 0; i < values.size(); i += 4) {
            String type = values.get(i).toLowerCase(Locale.ROOT);
            if (!type.equals("replica") && !type.equals("slave")) {
                throw new IllegalArgumentException("Invalid client class specified in buffer limit configuration.");
            }
            OptionalLong hard = memtoull(values.get(i + 1));
            OptionalLong soft = memtoull(values.get(i + 2));
            OptionalLong seconds = Snapshot.Config.strtoll(values.get(i + 3));
            if (hard.isEmpty() || soft.isEmpty() || seconds.isEmpty() || seconds.getAsLong() < 0) {
                throw new IllegalArgumentException(
                        "Error in hard, soft or soft_seconds setting in buffer limit configuration.");
            }
            outputHardLimit = hard.getAsLong();
            outputSoftLimit = soft.getAsLong();
            outputSoftSeconds = seconds.getAsLong();
        }
    }

    /** setConfigReplicaOfOption - "no one" 이면 마스터로 */
    private void replicaOf(List<String> values) {
        if (values.size() != 2) {
            throw new IllegalArgumentException("wrong number of arguments");
        }
        masterHost = null;
        if (values.get(0).equalsIgnoreCase("no") && values.get(1).equalsIgnoreCase("one")) {
            return;
        }
        OptionalLong parsed = Snapshot.Config.strtoll(values.get(1));
        if (parsed.isEmpty() || parsed.getAsLong() < 0 || parsed.getAsLong() > 65535) {
            throw new IllegalArgumentException("Invalid master port");
        }
        masterHost = values.get(0);
        masterPort = (int) parsed.getAsLong();
    }

    /** sdscatrepr - 따옴표로 감싸고 안 보이는 바이트는 \xHH */
    private static String repr(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            switch (b) {
                case '\\', '"' -> out.append('\\').append((char) b);
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case 7 -> out.append("\\a");
                case '\b' -> out.append("\\b");
                default -> {
                    if (b >= ' ' && b < 127) {
                        out.append((char) b);
                    } else {
                        out.append(String.format("\\x%02x", b & 0xff));
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}

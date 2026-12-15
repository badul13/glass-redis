package glassredis.persistence;

import glassredis.observe.Event;
import glassredis.observe.EventBus;
import glassredis.observe.RdbSnapshot;
import glassredis.store.Keyspace;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * RDB 스냅샷 저장·복구 - rdb.c rdbSave, rdbSaveBackground, rdbLoad
 * 실행 스레드 전용 - 파일 쓰기만 별도 스레드 (fork된 자식 역할)
 * SAVE는 직렬화부터 디스크 확정까지 실행 스레드에서, 그동안 명령 대기 (Redis와 동일)
 * Redis와 차이 - BGSAVE 직렬화도 fork 대신 실행 스레드에서, 그동안 명령 대기 (AOF 재작성과 같은 방식)
 */
public final class Snapshot {

    /** CONFIG_BGSAVE_RETRY_DELAY - 실패 후 자동 저장 재시도 간격 (초) */
    static final long RETRY_DELAY_SECONDS = 5;

    /** save 규칙 하나 - seconds 초가 지났고 그사이 changes 번 이상 바뀌면 BGSAVE */
    public record SaveParam(long seconds, long changes) {
    }

    /**
     * @param dir                     작업 폴더 (dir 설정)
     * @param filename                dbfilename - 기본 dump.rdb
     * @param saveParams              save - 비어 있으면 자동 저장·종료 시 저장 없음
     * @param stopWritesOnBgsaveError stop-writes-on-bgsave-error - BGSAVE 실패 시 쓰기 명령 거부
     */
    public record Config(Path dir, String filename, List<SaveParam> saveParams, boolean stopWritesOnBgsaveError) {

        /** save 기본값 - 3600초 1번, 300초 100번, 60초 10000번 */
        public static final List<SaveParam> DEFAULT_SAVE = List.of(
                new SaveParam(3600, 1), new SaveParam(300, 100), new SaveParam(60, 10000));

        public Config {
            saveParams = List.copyOf(saveParams);
        }

        public Config(Path dir, String filename) {
            this(dir, filename, DEFAULT_SAVE, true);
        }

        public static Config defaults(Path dir) {
            return new Config(dir, "dump.rdb");
        }

        /** save 설정 문자열 - 공백으로 나눠 해석, 빈 문자열이면 끔 */
        public static List<SaveParam> parseSave(String text) {
            return parseSave(text.isBlank() ? List.of() : List.of(text.strip().split("\\s+")));
        }

        /**
         * setConfigSaveOption - "초 횟수" 쌍 나열, 비었거나 "" 하나면 끔
         *
         * @throws IllegalArgumentException 쌍이 안 맞거나 초 1 미만·횟수 음수
         */
        public static List<SaveParam> parseSave(List<String> values) {
            if (values.size() == 1 && values.get(0).isEmpty()) {
                return List.of();
            }
            List<SaveParam> params = new ArrayList<>();
            for (int i = 0; i < values.size(); i += 2) {
                OptionalLong seconds = strtoll(values.get(i));
                OptionalLong changes = i + 1 < values.size() ? strtoll(values.get(i + 1)) : OptionalLong.empty();
                if (seconds.isEmpty() || changes.isEmpty() || seconds.getAsLong() < 1 || changes.getAsLong() < 0) {
                    throw new IllegalArgumentException("Invalid save parameters");
                }
                params.add(new SaveParam(seconds.getAsLong(), changes.getAsLong()));
            }
            return params;
        }

        /** strtoll(10진) 로 끝까지 읽힌 값 - 앞 공백·부호·0 허용, 넘치면 최대·최소로, 나머지가 남으면 빈 값 */
        public static OptionalLong strtoll(String text) {
            if (text.isEmpty()) {
                return OptionalLong.of(0);
            }
            if (!text.matches("\\s*[+-]?[0-9]+")) {
                return OptionalLong.empty();
            }
            BigInteger value = new BigInteger(text.strip());
            return OptionalLong.of(value.max(BigInteger.valueOf(Long.MIN_VALUE))
                    .min(BigInteger.valueOf(Long.MAX_VALUE)).longValue());
        }
    }

    /**
     * 진행 중 BGSAVE - 파일 확정까지 끝나면 future 완료
     *
     * @param written 완료 값은 쓰기에 걸린 ns
     */
    private record Bgsave(CompletableFuture<Long> written, long startNanos, String trigger, int bytes,
                          AtomicBoolean killed) {
    }

    /** killRDBChild 로 중단 - SIGUSR1 처럼 에러로 치지 않음 */
    private static final class Killed extends RuntimeException {
        Killed() {
            super("killed", null, false, false);
        }
    }

    private final Config config;
    private final Path file;
    /** SAVE 임시 파일 - temp-<pid>.rdb */
    private final Path temp;
    /** BGSAVE 임시 파일 - Redis 는 자식 pid 라 SAVE 와 이름이 다름, 종료 시 SAVE 와 겹쳐도 충돌 없음 */
    private final Path bgTemp;
    /** 중단 확인과 이름 바꾸기를 묶음 - kill 뒤 옛 스냅샷이 dump.rdb 를 덮지 않게 */
    private final Object replaceLock = new Object();
    private final EventBus events;
    /** 초 단위 현재 시각 - 테스트에서 교체 */
    private final LongSupplier clock;

    /** 파일 쓰기 - fork된 자식 프로세스 역할 */
    private final ExecutorService saveThread = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("glass-redis-rdb-bgsave").daemon(true).factory());

    /** server.dirty - 마지막 저장 뒤 변경 횟수 */
    private long dirty;
    /** server.dirty_before_bgsave - BGSAVE 시작 시점의 dirty */
    private long dirtyBeforeBgsave;
    /** server.lastsave - 기동 시각은 저장된 것으로 간주 */
    private long lastSave;
    /** server.lastbgsave_try */
    private long lastBgsaveTry;
    /** server.lastbgsave_status */
    private boolean lastBgsaveOk = true;
    /** 마지막으로 끝난 BGSAVE 의 종료 상태 - 중단도 실패 */
    private boolean lastDoneOk = true;
    /** server.rdb_bgsave_scheduled - AOF 재작성 끝나면 시작 */
    private boolean bgsaveScheduled;
    /** stat_rdb_saves */
    private long saves;

    private Bgsave bgsave;

    private RdbLoader.Result loadResult;

    /** rdbPopulateSaveInfo - 복제 백로그 없으면 null */
    private Supplier<RdbWriter.ReplInfo> replInfo = () -> null;

    public Snapshot(Config config) {
        this(config, EventBus.NONE);
    }

    public Snapshot(Config config, EventBus events) {
        this(config, events, () -> System.currentTimeMillis() / 1000);
    }

    Snapshot(Config config, LongSupplier clock) {
        this(config, EventBus.NONE, clock);
    }

    Snapshot(Config config, EventBus events, LongSupplier clock) {
        this.config = Objects.requireNonNull(config, "config");
        this.file = config.dir().resolve(config.filename());
        this.temp = config.dir().resolve("temp-" + ProcessHandle.current().pid() + ".rdb");
        this.bgTemp = config.dir().resolve("temp-bg-" + ProcessHandle.current().pid() + ".rdb");
        this.events = Objects.requireNonNull(events, "events");
        this.clock = clock;
        this.lastSave = clock.getAsLong();
    }

    public Config config() {
        return config;
    }

    public Path file() {
        return file;
    }

    /** 기동 시 복구 - AOF 꺼져 있을 때만 (loadDataFromDisk) */
    public RdbLoader.Result load(Keyspace keyspace) {
        return load(keyspace, RdbLoader.Options.MASTER);
    }

    /** 기동 복구·레플리카 전체 동기화 - 레플리카면 지난 만료 키도 유지 */
    public RdbLoader.Result load(Keyspace keyspace, RdbLoader.Options options) {
        // dbfilename "" - fopen("") 처럼 파일 없음으로
        loadResult = config.filename().isEmpty() ? RdbLoader.notExist() : RdbLoader.load(file, keyspace, options);
        return loadResult;
    }

    /** 기동 시 읽지 않았으면 null */
    public RdbLoader.Result loadResult() {
        return loadResult;
    }

    /** call() 뒤 server.dirty 누적 */
    public void addDirty(long count) {
        dirty += count;
    }

    public long dirty() {
        return dirty;
    }

    /** LASTSAVE - 마지막 저장 성공 시각 (초) */
    public long lastSave() {
        return lastSave;
    }

    public boolean saving() {
        return bgsave != null;
    }

    /** 저장 시점의 복제 정보 - 매 저장마다 호출, null 이면 보조 필드 생략 */
    public void replInfo(Supplier<RdbWriter.ReplInfo> supplier) {
        replInfo = supplier;
    }

    /** lastbgsave_status - checkDone() 이 true 를 낸 직후면 그 BGSAVE 의 결과 */
    public boolean lastBgsaveOk() {
        return lastBgsaveOk;
    }

    public long saves() {
        return saves;
    }

    /**
     * SAVE - 임시 파일에 쓰고 fsync 후 이름 바꾸기 (rdbSave)
     * 실패 시 임시 파일 삭제, 기존 dump.rdb 유지
     *
     * @param trigger 화면 표시용 - SAVE, 종료
     * @return 실패 사유 - 성공이면 null
     */
    public String save(Keyspace keyspace, String trigger) {
        saves++;
        long start = System.nanoTime();
        byte[] content = serialize(keyspace);
        long serializeNanos = System.nanoTime() - start;
        publishStarted(trigger, false, keyspace.size(), serializeNanos, content.length);
        String failure = writeFile(content);
        if (failure == null) {
            long saved = dirty;
            dirty = 0;
            lastSave = clock.getAsLong();
            lastBgsaveOk = true;
            System.out.println("[glass-redis] DB saved on disk");
            long total = System.nanoTime() - start;
            publishFinished(trigger, false, content.length, total, total - serializeNanos, saved);
        } else {
            publishFailed(trigger, false, failure);
        }
        return failure;
    }

    /**
     * BGSAVE·자동 저장 시작 - rdbSaveBackground
     * 다른 백그라운드 작업 확인은 호출하는 쪽 몫 (hasActiveChildProcess)
     * 완료 처리는 checkDone
     *
     * @param trigger 화면 표시용 - BGSAVE, 예약된 BGSAVE, save 규칙
     */
    public void saveInBackground(Keyspace keyspace, String trigger) {
        saves++;
        dirtyBeforeBgsave = dirty;
        lastBgsaveTry = clock.getAsLong();
        bgsaveScheduled = false;
        long start = System.nanoTime();
        // 실행 스레드는 순회까지, EOF·CRC64 는 쓰기 스레드에서 (자식 프로세스 몫)
        RdbWriter.Body body = serializeBody(keyspace);
        int bytes = body.finishedLength();
        publishStarted(trigger, true, keyspace.size(), System.nanoTime() - start, bytes);
        AtomicBoolean killed = new AtomicBoolean();
        CompletableFuture<Long> written = CompletableFuture.supplyAsync(() -> {
            long writeStart = System.nanoTime();
            String failure = writeFile(body.finish(), bgTemp, killed);
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
            return System.nanoTime() - writeStart;
        }, saveThread);
        bgsave = new Bgsave(written, start, trigger, bytes, killed);
    }

    /**
     * killRDBChild - 진행 중 BGSAVE 중단, 임시 파일 삭제
     * 이미 파일을 확정했으면 효과 없음 (끝난 자식에 보낸 신호)
     */
    public void killBackground() {
        if (bgsave != null) {
            synchronized (replaceLock) {
                bgsave.killed().set(true);
            }
        }
    }

    /** 마지막으로 끝난 BGSAVE 가 정상 종료 - 중단·실패면 false (updateSlavesWaitingBgsave 의 bgsaveerr) */
    public boolean lastDoneOk() {
        return lastDoneOk;
    }

    /**
     * serverCron - BGSAVE 끝났으면 결과 반영 (backgroundSaveDoneHandlerDisk)
     *
     * @return 이번에 끝났으면 true
     */
    public boolean checkDone() {
        if (bgsave == null || !bgsave.written().isDone()) {
            return false;
        }
        Bgsave done = bgsave;
        bgsave = null;
        long total = System.nanoTime() - done.startNanos();
        boolean killed = done.written().handle((ok, e) -> e != null && e.getCause() instanceof Killed).join();
        lastDoneOk = !done.written().isCompletedExceptionally();
        if (killed) {
            // SIGUSR1 - lastbgsave_status 그대로
            System.err.println("[glass-redis] 백그라운드 RDB 저장이 중단됐습니다 (신호 10)");
            publishFailed(done.trigger(), true, "aborted, no replica waiting");
        } else if (done.written().isCompletedExceptionally()) {
            lastBgsaveOk = false;
            String reason = done.written().handle((ok, e) -> e.getCause() == null
                    ? e.getMessage() : e.getCause().getMessage()).join();
            System.err.println("[glass-redis] 백그라운드 RDB 저장 실패: " + reason);
            publishFailed(done.trigger(), true, reason);
        } else {
            // 저장하는 동안 들어온 변경은 남김
            dirty -= dirtyBeforeBgsave;
            lastSave = clock.getAsLong();
            lastBgsaveOk = true;
            System.out.printf("[glass-redis] 백그라운드 RDB 저장 완료 (%dms)%n", total / 1_000_000);
            publishFinished(done.trigger(), true, done.bytes(), total, done.written().join(), dirtyBeforeBgsave);
        }
        return true;
    }

    private void publishStarted(String trigger, boolean background, int keys, long serializeNanos, int bytes) {
        if (events.enabled()) {
            events.publish(new Event.RdbSaveStarted(trigger, background, keys, dirty, serializeNanos, bytes));
        }
    }

    private void publishFinished(String trigger, boolean background, int bytes, long totalNanos, long writeNanos,
                                 long saved) {
        if (events.enabled()) {
            events.publish(new Event.RdbSaveFinished(trigger, background, bytes, totalNanos, writeNanos, saved,
                    dirty));
        }
    }

    private void publishFailed(String trigger, boolean background, String reason) {
        if (events.enabled()) {
            events.publish(new Event.RdbSaveFailed(trigger, background, reason));
        }
    }

    /**
     * 대시보드용 - 실행 스레드에서
     *
     * @param otherChild AOF 재작성 진행 중
     */
    public RdbSnapshot view(boolean otherChild) {
        long now = clock.getAsLong();
        long fileBytes;
        try {
            // 같은 이름의 폴더 - 파일 없음으로
            fileBytes = Files.isRegularFile(file) ? Files.size(file) : -1;
        } catch (IOException e) {
            fileBytes = -1;
        }
        List<RdbSnapshot.Rule> rules = config.saveParams().stream()
                .map(p -> new RdbSnapshot.Rule(p.seconds(), p.changes()))
                .toList();
        // retryAllowed 의 경계 - now - try > 5 가 되는 첫 초
        long retryIn = lastBgsaveOk ? 0 : Math.max(0, lastBgsaveTry + RETRY_DELAY_SECONDS + 1 - now);
        RdbLoader.Result loaded = loadResult;
        return new RdbSnapshot(config.filename(), fileBytes, rules, dirty, lastSave, now - lastSave,
                bgsave != null, bgsave == null ? null : bgsave.trigger(), bgsave == null ? 0 : dirtyBeforeBgsave,
                bgsaveScheduled, lastBgsaveOk, retryIn, deniesWrites(), otherChild, saves,
                loaded == null ? "AOF" : loaded.status().name(), loaded == null ? 0 : loaded.keys(),
                loaded == null ? 0 : loaded.expired(), loaded == null ? 0 : loaded.bytes(),
                loaded == null ? 0 : loaded.elapsedMillis());
    }

    /** serverCron - 지금 맞는 save 규칙, 없으면 null */
    public SaveParam dueSaveParam() {
        long now = clock.getAsLong();
        for (SaveParam param : config.saveParams()) {
            if (dirty >= param.changes() && now - lastSave > param.seconds() && retryAllowed(now)) {
                return param;
            }
        }
        return null;
    }

    /** BGSAVE SCHEDULE - AOF 재작성 끝나면 시작 */
    public void scheduleBgsave() {
        bgsaveScheduled = true;
    }

    /** 예약된 BGSAVE 를 지금 시작해도 되는지 - 실패 직후면 재시도 간격 대기 */
    public boolean scheduledBgsaveDue() {
        return bgsaveScheduled && retryAllowed(clock.getAsLong());
    }

    private boolean retryAllowed(long now) {
        return lastBgsaveOk || now - lastBgsaveTry > RETRY_DELAY_SECONDS;
    }

    /** writeCommandsDeniedByDiskError 의 RDB 쪽 */
    public boolean deniesWrites() {
        return config.stopWritesOnBgsaveError() && !config.saveParams().isEmpty() && !lastBgsaveOk;
    }

    /**
     * 종료 - 진행 중 BGSAVE 정리 후 save 규칙 있으면 마지막 저장 (prepareForShutdown)
     *
     * @return 실패 사유 - 성공이거나 저장 안 하면 null
     */
    public String shutdown(Keyspace keyspace) {
        close();
        if (config.saveParams().isEmpty()) {
            return null;
        }
        return save(keyspace, "shutdown");
    }

    /**
     * 저장 없이 정리 - 진행 중 BGSAVE 는 기다리지 않고 중단 (prepareForShutdown 의 killRDBChild + rdbRemoveTempFile)
     * 중단 뒤엔 dump.rdb 를 덮지 않음 - 확인·이름 바꾸기가 같은 잠금
     */
    public void close() {
        killForShutdown();
        saveThread.shutdown();
    }

    /**
     * finishShutdown 의 killRDBChild + rdbRemoveTempFile - 종료가 실패해 계속 돌 수 있어 쓰기 스레드는 유지
     * 결과 처리(checkDone) 없이 버림 - lastbgsave_status 그대로
     */
    public void killForShutdown() {
        if (bgsave != null) {
            System.err.println("[glass-redis] There is a child saving an .rdb. Killing it!");
            killBackground();
            bgsave = null;
            try {
                // 쓰기 스레드가 아직 쓰는 중이면 지우지 못함 - 그 스레드가 중단을 보고 직접 지움
                Files.deleteIfExists(bgTemp);
            } catch (IOException ignored) {
                // 쓰는 중 - 쓰기 스레드 몫
            }
        }
    }

    /** rdbRemoveTempFile - 두 번째 SIGINT 즉시 종료 때 */
    public void removeTempFiles() {
        for (Path path : List.of(temp, bgTemp)) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // 쓰는 중 - 종료 중이라 무시
            }
        }
    }

    private byte[] serialize(Keyspace keyspace) {
        return serializeBody(keyspace).finish();
    }

    private RdbWriter.Body serializeBody(Keyspace keyspace) {
        Runtime runtime = Runtime.getRuntime();
        return RdbWriter.serialize(keyspace, clock.getAsLong(), runtime.totalMemory() - runtime.freeMemory(), false,
                replInfo.get(), true);
    }

    private String writeFile(byte[] content) {
        return writeFile(content, temp, new AtomicBoolean());
    }

    /**
     * 임시 파일 → fsync → 이름 바꾸기, 실패 시 임시 파일 삭제 (rdbSaveInternal, rdbSave)
     *
     * @param killed 이름 바꾸기 전에 서면 임시 파일 지우고 Killed
     * @return 실패 사유 - Redis 로그 문구 그대로, 성공이면 null
     */
    private String writeFile(byte[] content, Path temp, AtomicBoolean killed) {
        Path root = config.dir().toAbsolutePath().normalize();
        FileChannel channel;
        try {
            channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (IOException e) {
            return "Failed opening the temp RDB file " + temp.getFileName() + " (in server root dir " + root
                    + ") for saving: " + Fsync.strerror(e);
        }
        String step = "rdbSaveRio";
        try (channel) {
            ByteBuffer out = ByteBuffer.wrap(content);
            while (out.hasRemaining()) {
                channel.write(out);
            }
            step = "fsync";
            channel.force(true);
        } catch (IOException e) {
            deleteQuietly(temp);
            return "Write error while saving DB to the disk(" + step + "): " + Fsync.strerror(e);
        }
        try {
            synchronized (replaceLock) {
                if (killed.get()) {
                    Files.deleteIfExists(temp);
                    throw new Killed();
                }
                if (config.filename().isEmpty()) {
                    throw new NoSuchFileException(""); // rename(temp, "")
                }
                Fsync.replace(temp, file);
            }
        } catch (IOException e) {
            deleteQuietly(temp);
            return "Error moving temp DB file " + temp.getFileName() + " on the final destination "
                    + config.filename() + " (in server root dir " + root + "): " + Fsync.strerror(e);
        }
        try {
            // rdbSave - 이름 바꾼 뒤 폴더도 fsync, 실패면 저장 실패
            Fsync.directoryOf(file);
        } catch (IOException e) {
            return "Failed to fsync directory while saving DB: " + Fsync.strerror(e);
        }
        return null;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 다음 저장이 덮어씀
        }
    }
}

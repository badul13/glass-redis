package glassredis;

import glassredis.persistence.AppendOnlyLog;
import glassredis.persistence.Snapshot.SaveParam;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 기대값은 redis-server 7.2.4 에 같은 옵션을 준 결과 */
class OptionsTest {

    private static void rejects(String message, String... args) {
        assertEquals(message, assertThrows(Options.ConfigError.class, () -> Options.parse(args)).getMessage());
    }

    @Test
    @DisplayName("정수 설정 - 범위 밖·정수 아님 거부")
    void integers() {
        rejects("argument must be between 1 and 2147483647 inclusive", "--repl-ping-replica-period", "0");
        rejects("argument must be between 0 and 65535 inclusive", "--port", "65536");
        rejects("argument couldn't be parsed into an integer", "--repl-timeout", "ten");
        assertEquals(1, Options.parse("--repl-ping-slave-period", "1").replication().pingPeriod());
    }

    @Test
    @DisplayName("메모리 설정 - 단위 해석, 최솟값 미만·해석 불가 거부")
    void memory() {
        assertEquals(1024, Options.parse("--auto-aof-rewrite-min-size", "1KB").aof().rewriteMinSize());
        assertEquals(1000, Options.parse("--auto-aof-rewrite-min-size", "1k").aof().rewriteMinSize());
        rejects("argument must be between 1 and 9223372036854775807 inclusive", "--repl-backlog-size", "0mb");
        rejects("argument must be between 0 and 9223372036854775807 inclusive",
                "--auto-aof-rewrite-min-size", "9223372036854775808");
        rejects("argument must be a memory value", "--auto-aof-rewrite-min-size", "1.5mb");
        rejects("argument must be a memory value", "--auto-aof-rewrite-min-size", "-1");
    }

    @Test
    @DisplayName("save - 따옴표 없이도, 여러 번이면 이어 붙임, 빈 값은 끔")
    void save() {
        assertEquals(List.of(new SaveParam(10, 2)), Options.parse("--save", "10 2").rdb().saveParams());
        assertEquals(List.of(new SaveParam(10, 2)), Options.parse("--save", "10", "2").rdb().saveParams());
        assertEquals(List.of(new SaveParam(10, 2), new SaveParam(20, 3)),
                Options.parse("--save", "10 2", "--save", "20 3").rdb().saveParams());
        assertEquals(List.of(), Options.parse("--save", "10 2", "--save", "").rdb().saveParams());
        Options noValue = Options.parse("--save", "--port", "7000");
        assertEquals(List.of(), noValue.rdb().saveParams());
        assertEquals(7000, noValue.port);
        rejects("Invalid save parameters", "--save", "3600");
        rejects("Invalid save parameters", "--save", "0 1");
        rejects("Invalid save parameters", "--save", "a b");
    }

    @Test
    @DisplayName("dir - 있는 폴더만, 상대 경로는 앞선 dir 기준")
    void dir(@TempDir Path temp) throws Exception {
        Files.createDirectories(temp.resolve("a/b"));
        Files.createFile(temp.resolve("f"));
        assertEquals(temp.resolve("a/b"), Options.parse("--dir", temp.resolve("a").toString(), "--dir", "b").rdb().dir());
        rejects("No such file or directory", "--dir", temp.resolve("none").toString());
        rejects("Not a directory", "--dir", temp.resolve("f").toString());
    }

    @Test
    @DisplayName("dbfilename - 경로 거부, 빈 이름은 허용")
    void dbfilename() {
        rejects("dbfilename can't be a path, just a filename", "--dbfilename", "a/b.rdb");
        assertEquals("", Options.parse("--dbfilename", "").rdb().filename());
    }

    @Test
    @DisplayName("replicaof - 포트 범위, no one")
    void replicaof() {
        Options replica = Options.parse("--replicaof", "127.0.0.1", "6999");
        assertEquals("127.0.0.1", replica.masterHost);
        assertEquals(6999, replica.masterPort);
        assertEquals(6999, Options.parse("--slaveof", "127.0.0.1 6999").masterPort);
        assertNull(Options.parse("--replicaof", "no", "one").masterHost);
        for (String port : List.of("70000", "-1", "abc")) {
            rejects("Invalid master port", "--replicaof", "127.0.0.1", port);
        }
        rejects("wrong number of arguments", "--replicaof", "127.0.0.1");
    }

    @Test
    @DisplayName("client-output-buffer-limit - 음수 초·모르는 클래스 거부")
    void outputBufferLimit() {
        assertEquals(1 << 20, Options.parse("--client-output-buffer-limit", "slave 1mb 1mb 1").replication().outputHardLimit());
        rejects("Error in hard, soft or soft_seconds setting in buffer limit configuration.",
                "--client-output-buffer-limit", "replica 1 2 -1");
        rejects("Wrong number of arguments in buffer limit configuration.", "--client-output-buffer-limit", "replica 1 2");
        rejects("Invalid client class specified in buffer limit configuration.", "--client-output-buffer-limit", "foo 1 2 3");
    }

    @Test
    @DisplayName("인자 나누기 - 값 없는 옵션, 한 인자에 이름과 값, 남는 값 거부")
    void arguments() {
        Options options = Options.parse("--no-dashboard", "--port 7000", "--appendfsync", "ALWAYS", "-b", "0.0.0.0");
        assertFalse(options.dashboard);
        assertEquals(7000, options.port);
        assertEquals(AppendOnlyLog.FsyncPolicy.ALWAYS, options.aof().fsync());
        assertEquals("0.0.0.0", options.bind);
        rejects("wrong number of arguments", "--port", "1", "2");
        rejects("wrong number of arguments", "--port");
        rejects("Bad directive or wrong number of arguments", "--nosuch", "1");
    }

    @Test
    @DisplayName("오류 안내 - 줄 번호와 그 줄 원문")
    void report() {
        Options.ConfigError error = assertThrows(Options.ConfigError.class,
                () -> Options.parse("--appendonly", "yes", "--port", "-1"));
        assertEquals("""

                *** FATAL CONFIG FILE ERROR (glass-redis) ***
                Reading the configuration file, at line 3
                >>> 'port "-1"'
                argument must be between 0 and 65535 inclusive""", error.report());
    }
}

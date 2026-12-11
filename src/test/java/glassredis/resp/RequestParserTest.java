package glassredis.resp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestParserTest {

    @Test
    @DisplayName("몇 바이트씩 끊겨 와도 결과는 같음")
    void anyChunkSize() throws RespProtocolException {
        String big = "x".repeat(100_000);
        String input = "*2\r\n$4\r\nECHO\r\n$6\r\nab\r\ncd\r\n"
                + "PING  \"a b\"\r\n"
                + "*0\r\n\r\n"
                + "*3\r\n$3\r\nSET\r\n$0\r\n\r\n$" + big.length() + "\r\n" + big + "\r\n"
                + "PING\n";
        List<List<String>> expected = List.of(List.of("ECHO", "ab\r\ncd"), List.of("PING", "a b"),
                List.of(), List.of(), List.of("SET", "", big), List.of("PING"));

        for (int size : new int[]{1, 2, 3, 7, 1000, 16 * 1024, input.length()}) {
            assertEquals(expected, parse(new RequestParser(), input, size), size + "바이트씩");
        }
    }

    @Test
    @DisplayName("덜 온 명령은 null, 나머지가 오면 이어서 완성")
    void resumes() throws RespProtocolException {
        RequestParser parser = new RequestParser();

        assertEquals(List.of(), parse(parser, "*2\r\n$3\r\nGET\r\n$1\r", 100));
        assertEquals(List.of(List.of("GET", "k")), parse(parser, "\nk\r\n", 100));
        assertNull(parser.next());
    }

    @Test
    @DisplayName("프레이밍이 깨지면 예외 - Redis 와 같은 문구")
    void protocolErrors() {
        assertError("Protocol error: invalid multibulk length", "*x\r\n");
        assertError("Protocol error: invalid bulk length", "*1\r\n$-1\r\n");
        assertError("Protocol error: expected '$', got '+'", "*1\r\n+OK\r\n");
        assertError("Protocol error: unbalanced quotes in request", "SET \"a\r\n");
    }

    @Test
    @DisplayName("줄 끝 없이 64KB 를 넘으면 예외")
    void tooLongLine() {
        String filler = "1".repeat(64 * 1024 + 1);

        assertError("Protocol error: too big inline request", filler);
        assertError("Protocol error: too big mbulk count string", "*" + filler);
        assertError("Protocol error: too big bulk count string", "*1\r\n$" + filler);
    }

    @Test
    @DisplayName("해석 안 한 바이트를 꺼내면 그 뒤로는 빈 상태")
    void takeRemaining() throws RespProtocolException {
        RequestParser parser = new RequestParser();
        parser.feed(ByteBuffer.wrap(bytes("PING\r\nREPLCONF AC")));

        assertEquals("PING", new String(parser.next().get(0), StandardCharsets.UTF_8));
        assertArrayEquals(bytes("REPLCONF AC"), parser.takeRemaining());
        assertNull(parser.next());
    }

    private static void assertError(String message, String input) {
        RequestParser parser = new RequestParser();
        assertEquals(message, assertThrows(RespProtocolException.class,
                () -> parse(parser, input, input.length())).getMessage());
    }

    /** size 바이트씩 넣으며 완성된 명령 모으기 */
    private static List<List<String>> parse(RequestParser parser, String input, int size)
            throws RespProtocolException {
        byte[] all = bytes(input);
        List<List<String>> commands = new ArrayList<>();
        for (int at = 0; at < all.length; at += size) {
            parser.feed(ByteBuffer.wrap(all, at, Math.min(size, all.length - at)));
            List<byte[]> argv;
            while ((argv = parser.next()) != null) {
                commands.add(argv.stream().map(arg -> new String(arg, StandardCharsets.UTF_8)).toList());
            }
        }
        return commands;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}

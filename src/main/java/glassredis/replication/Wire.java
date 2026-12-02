package glassredis.replication;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 복제 쪽 공용 도움 - RESP 인코딩, 인자 바이트 변환, 로그 */
final class Wire {

    private Wire() {
    }

    /** *<n>\r\n$<len>\r\n<arg>\r\n... */
    static byte[] command(List<byte[]> argv) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(ascii("*" + argv.size() + "\r\n"));
        for (byte[] arg : argv) {
            out.writeBytes(ascii("$" + arg.length + "\r\n"));
            out.writeBytes(arg);
            out.writeBytes(ascii("\r\n"));
        }
        return out.toByteArray();
    }

    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /** 인자 바이트 그대로 - 에러 메시지에 되돌려 보낼 때 */
    static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    static void log(String format, Object... args) {
        System.out.println("[glass-redis] " + String.format(format, args));
    }
}

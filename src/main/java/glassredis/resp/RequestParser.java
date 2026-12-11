package glassredis.resp;

import glassredis.store.encoding.LongStrings;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 명령 해석 - 받은 만큼만 진행하고 덜 왔으면 다음 읽기에 이어서 (processInputBuffer)
 * 소켓 대기 없음 - 이벤트 루프용, 블로킹 읽기는 {@link RespReader}
 */
public final class RequestParser {

    /** 줄 끝이 아직 안 옴 */
    private static final int NOT_FOUND = -1;

    /** PROTO_MBULK_BIG_ARG - 이 이상은 버퍼에 쌓지 않고 인자 배열로 바로 */
    private static final int BIG_ARG = 32 * 1024;
    /** 큰 인자 배열의 첫 크기 - 헤더 길이만 믿고 선할당하지 않음 */
    private static final int INITIAL_BIG_ARG = 64 * 1024;

    /** querybuf - 유효 구간은 [pos, count) */
    private byte[] buf = new byte[RespReader.IO_BUFFER_SIZE];
    private int pos;
    private int count;

    /** 읽는 중인 배열 형식 명령 - 없으면 null */
    private List<byte[]> argv;
    /** multibulklen - 남은 인자 수 */
    private int argumentsLeft;
    /** bulklen - 길이 줄을 아직 안 읽었으면 -1 */
    private int bulkLength = -1;

    /** 읽는 중인 큰 인자 - 없으면 null */
    private byte[] big;
    private int bigRead;

    /** 소켓에서 읽은 바이트 추가 */
    public void feed(ByteBuffer received) {
        int length = received.remaining();
        int unread = count - pos;
        if (buf.length - count < length) {
            // 뒤가 모자람 - 앞으로 당기거나, 그래도 모자라면 큰 배열로
            byte[] target = buf.length - unread < length ? new byte[2 * (unread + length)] : buf;
            System.arraycopy(buf, pos, target, 0, unread);
            buf = target;
            pos = 0;
            count = unread;
        }
        received.get(buf, count, length);
        count += length;
    }

    /** 아직 해석 안 한 바이트를 꺼냄 - 연결을 블로킹 방식으로 넘길 때 */
    public byte[] takeRemaining() {
        byte[] rest = Arrays.copyOfRange(buf, pos, count);
        pos = count;
        return rest;
    }

    /**
     * 다음 명령
     *
     * @return 덜 왔으면 null, 빈 줄·빈 배열이면 빈 리스트
     * @throws RespProtocolException 프레이밍 손상 시
     */
    public List<byte[]> next() throws RespProtocolException {
        if (argv != null) {
            return nextMultibulk();
        }
        if (pos == count) {
            pos = 0;
            count = 0;
            return null;
        }
        return buf[pos] == '*' ? nextMultibulk() : nextInline();
    }

    /** processInlineBuffer */
    private List<byte[]> nextInline() throws RespProtocolException {
        int newline = lineEnd('\n', "too big inline request");
        if (newline == NOT_FOUND) {
            return null;
        }
        byte[] line = Arrays.copyOfRange(buf, pos, newline);
        int length = line.length > 0 && line[line.length - 1] == '\r' ? line.length - 1 : line.length;
        List<byte[]> args = RespReader.splitArgs(line, length);
        if (args == null) {
            throw new RespProtocolException("unbalanced quotes in request");
        }
        pos = newline + 1;
        return args;
    }

    /** processMultibulkBuffer */
    private List<byte[]> nextMultibulk() throws RespProtocolException {
        if (argv == null) {
            int cr = numberLineEnd("too big mbulk count string");
            if (cr == NOT_FOUND) {
                return null;
            }
            // 정수 아님도 한도 초과와 같은 에러
            long arguments = LongStrings.parse(buf, pos + 1, cr, Long.MAX_VALUE);
            if (arguments > Integer.MAX_VALUE) {
                throw new RespProtocolException("invalid multibulk length");
            }
            pos = cr + 2;
            if (arguments <= 0) {
                return List.of();
            }
            argumentsLeft = (int) arguments;
            // 개수만 믿고 크게 잡지 않음 - argv_len = min(multibulklen, 1024)
            argv = new ArrayList<>(Math.min(argumentsLeft, 1024));
        }
        while (argumentsLeft > 0) {
            if (bulkLength == -1 && !readBulkLength()) {
                return null;
            }
            byte[] argument = readBulk();
            if (argument == null) {
                return null;
            }
            argv.add(argument);
            argumentsLeft--;
            bulkLength = -1;
        }
        List<byte[]> complete = argv;
        argv = null;
        return complete;
    }

    /** "$<길이>" 줄 - 덜 왔으면 false */
    private boolean readBulkLength() throws RespProtocolException {
        int cr = numberLineEnd("too big bulk count string");
        if (cr == NOT_FOUND) {
            return false;
        }
        if (buf[pos] != '$') {
            throw new RespProtocolException("expected '$', got '" + RespReader.printable(buf[pos] & 0xff) + "'");
        }
        long length = LongStrings.parse(buf, pos + 1, cr, Long.MAX_VALUE);
        if (length < 0 || length > RespReader.MAX_BULK_LENGTH) {
            throw new RespProtocolException("invalid bulk length");
        }
        pos = cr + 2;
        bulkLength = (int) length;
        return true;
    }

    /** 데이터 + 뒤 2바이트(확인 없이 건너뜀) - 덜 왔으면 null */
    private byte[] readBulk() {
        if (bulkLength >= BIG_ARG) {
            return readBig();
        }
        if (count - pos < bulkLength + 2) {
            return null;
        }
        byte[] data = Arrays.copyOfRange(buf, pos, pos + bulkLength);
        pos += bulkLength + 2;
        return data;
    }

    private byte[] readBig() {
        if (big == null) {
            big = new byte[Math.min(bulkLength, INITIAL_BIG_ARG)];
            bigRead = 0;
        }
        while (bigRead < bulkLength && pos < count) {
            if (bigRead == big.length) {
                big = Arrays.copyOf(big, (int) Math.min(bulkLength, big.length * 2L));
            }
            int n = Math.min(big.length - bigRead, count - pos);
            System.arraycopy(buf, pos, big, bigRead, n);
            bigRead += n;
            pos += n;
        }
        if (bigRead < bulkLength || count - pos < 2) {
            return null;
        }
        pos += 2;
        byte[] data = big;
        big = null;
        return data;
    }

    /** \r 위치 - 뒤 1바이트(\n 자리)까지 와야 완성 */
    private int numberLineEnd(String tooBig) throws RespProtocolException {
        int cr = lineEnd('\r', tooBig);
        return cr != NOT_FOUND && cr + 1 < count ? cr : NOT_FOUND;
    }

    /** 줄 끝 위치 - 없이 64KB 넘게 쌓였으면 에러, 0x00 뒤로는 안 찾음 (strchr) */
    private int lineEnd(char target, String tooBig) throws RespProtocolException {
        for (int i = pos; i < count && buf[i] != 0; i++) {
            if (buf[i] == target) {
                return i;
            }
        }
        if (count - pos > RespReader.MAX_INLINE_LENGTH) {
            throw new RespProtocolException(tooBig);
        }
        return NOT_FOUND;
    }
}

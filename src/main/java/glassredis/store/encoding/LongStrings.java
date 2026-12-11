package glassredis.store.encoding;

import java.nio.charset.StandardCharsets;

/**
 * 10진 정수 표기 ↔ long - Redis util.c string2ll, ll2string
 * 명령 인자 해석, 문자열 int 인코딩 판정, listpack·intset 정수 판정이 모두 이 규칙 하나
 */
public final class LongStrings {

    /** LONG_STR_SIZE - long 10진수 표기 최대 길이 + 1 */
    private static final int LONG_STR_SIZE = 21;

    /** 10을 곱해도 안 넘치는 최솟값 */
    private static final long MIN_BEFORE_MULTIPLY = Long.MIN_VALUE / 10;

    private LongStrings() {
    }

    /**
     * 되돌렸을 때 같은 바이트가 되는 표기만 정수 인정 - string2ll, 아니면 null
     * "007", "+1", "-0", " 1", "1 " 은 정수 아님, 범위 넘침도 null
     */
    public static Long parse(byte[] s) {
        long value = parse(s, 0, s.length, 0);
        return value != 0 || isZero(s, 0, s.length) ? Long.valueOf(value) : null;
    }

    /**
     * s[from, to) 의 정수 - 객체 생성 없음
     *
     * @param invalid 정수 아닐 때 반환값
     */
    public static long parse(byte[] s, int from, int to, long invalid) {
        int len = to - from;
        if (len <= 0 || len >= LONG_STR_SIZE) {
            return invalid;
        }
        if (isZero(s, from, to)) {
            return 0;
        }
        int i = from;
        boolean negative = false;
        if (s[i] == '-') {
            negative = true;
            i++;
            if (i == to) {
                return invalid;
            }
        }
        if (s[i] < '1' || s[i] > '9') {
            return invalid;
        }
        // 음수로 누적 - Long.MIN_VALUE 까지 담김
        long v = -(s[i++] - '0');
        while (i < to) {
            int digit = s[i++] - '0';
            if (digit < 0 || digit > 9 || v < MIN_BEFORE_MULTIPLY) {
                return invalid;
            }
            v *= 10;
            if (v < Long.MIN_VALUE + digit) {
                return invalid;
            }
            v -= digit;
        }
        if (negative) {
            return v;
        }
        return v == Long.MIN_VALUE ? invalid : -v;
    }

    private static boolean isZero(byte[] s, int from, int to) {
        return to - from == 1 && s[from] == '0';
    }

    /** ll2string */
    public static byte[] toBytes(long value) {
        return Long.toString(value).getBytes(StandardCharsets.US_ASCII);
    }
}

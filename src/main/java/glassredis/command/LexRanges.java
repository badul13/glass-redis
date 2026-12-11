package glassredis.command;

import glassredis.store.LexRange;

import java.util.Arrays;

/**
 * ZRANGE BYLEX 의 min max 파싱 - zslParseLexRange
 * [ 포함, ( 제외, - + 는 끝 없음 - 접두 없는 값은 에러
 */
public final class LexRanges {

    private LexRanges() {
    }

    /** 둘 중 하나라도 형식 오류면 null */
    public static LexRange parse(byte[] min, byte[] max) {
        byte[] minValue = bound(min);
        byte[] maxValue = bound(max);
        if (minValue == null || maxValue == null) {
            return null;
        }
        // 끝 없음은 제외로 - "- -" "+ +" 를 빈 구간으로 만듦
        return new LexRange(minValue, min[0] != '[', maxValue, max[0] != '[');
    }

    /** zslParseLexRangeItem - 형식 오류면 null */
    private static byte[] bound(byte[] text) {
        if (text.length == 0) {
            return null;
        }
        // C 문자열 - "-\0..." 도 "-"
        boolean single = text.length == 1 || text[1] == 0;
        return switch (text[0]) {
            case '-' -> single ? LexRange.MIN : null;
            case '+' -> single ? LexRange.MAX : null;
            case '[', '(' -> Arrays.copyOfRange(text, 1, text.length);
            default -> null;
        };
    }
}

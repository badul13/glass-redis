package glassredis.store;

import java.util.Arrays;

/**
 * 멤버 사전순 구간 - zlexrangespec
 * 양 끝 개별 제외 가능, 끝 없음은 MIN·MAX 배열 자체로 표시 (shared.minstring·maxstring)
 */
public record LexRange(byte[] min, boolean minExclusive, byte[] max, boolean maxExclusive) {

    /** "-" - 내용이 아닌 배열 자체로 구별 */
    public static final byte[] MIN = {};
    /** "+" - 내용이 아닌 배열 자체로 구별 */
    public static final byte[] MAX = {};

    public boolean aboveMin(byte[] member) {
        int order = compare(member, min);
        return minExclusive ? order > 0 : order >= 0;
    }

    public boolean belowMax(byte[] member) {
        int order = compare(member, max);
        return maxExclusive ? order < 0 : order <= 0;
    }

    /** 빈 구간 - [b [a, (a [a 등 */
    public boolean isEmpty() {
        int order = compare(min, max);
        return order > 0 || (order == 0 && (minExclusive || maxExclusive));
    }

    /** sdscmplex */
    private static int compare(byte[] a, byte[] b) {
        if (a == b) {
            return 0;
        }
        if (a == MIN || b == MAX) {
            return -1;
        }
        if (a == MAX || b == MIN) {
            return 1;
        }
        return Arrays.compareUnsigned(a, b);
    }
}

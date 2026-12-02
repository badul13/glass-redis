package glassredis.replication;

import java.security.SecureRandom;

/**
 * 복제 이력 ID - server.replid, replid2, second_replid_offset
 * 바뀌는 경우는 아래 메서드뿐 - 마스터 쪽(백로그 생성·해제)과 레플리카 쪽(동기화·승격)이 부름, 실행 스레드 전용
 */
final class ReplicationIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** server.replid */
    private String replid;
    /** server.replid2 */
    private String replid2;
    /** server.second_replid_offset */
    private long secondReplidOffset;

    String replid() {
        return replid;
    }

    String replid2() {
        return replid2;
    }

    long secondReplidOffset() {
        return secondReplidOffset;
    }

    /** changeReplicationId - 새 이력 시작 (기동, 백로그 생성·해제) */
    void change() {
        replid = randomHex(Replicator.ID_SIZE);
    }

    /** clearReplicationId2 */
    void clearSecond() {
        replid2 = "0".repeat(Replicator.ID_SIZE);
        secondReplidOffset = -1;
    }

    /** shiftReplicationId - 레플리카에서 승격, 지금 ID 는 이 오프셋까지 두 번째로 */
    void shift(long masterReplOffset) {
        replid2 = replid;
        secondReplidOffset = masterReplOffset + 1;
        change();
    }

    /** 마스터 ID 를 그대로 씀 - 전체 동기화 성공, 기동 시 저장된 레플리카 정보 */
    void adopt(String masterReplid) {
        replid = masterReplid;
    }

    /** +CONTINUE 에 새 ID - 옛 ID 는 이 오프셋까지 두 번째로 */
    void masterChanged(String oldReplid, String newReplid, long masterReplOffset) {
        replid2 = oldReplid;
        secondReplidOffset = masterReplOffset + 1;
        replid = newReplid;
    }

    /** 기동 시 마스터로 RDB 로드 - 저장된 ID 를 두 번째로 (그 오프셋 다음까지 유효) */
    void restoreSecond(String savedReplid, long savedOffset) {
        replid2 = savedReplid;
        secondReplidOffset = savedOffset + 1;
    }

    /** getRandomHexChars */
    static String randomHex(int length) {
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            out.append(Character.forDigit(RANDOM.nextInt(16), 16));
        }
        return out.toString();
    }
}

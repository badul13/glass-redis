package glassredis.replication;

import glassredis.observe.ReplicationSnapshot;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 복제 흐름 타임라인 - 대시보드 복제 탭
 * 화면을 늦게 열어도 흐름이 보이게 최근 것을 들고 있다가 스냅샷에 실음, 실행 스레드 전용
 */
final class ReplicationEvents {

    /** 타임라인에 남길 개수 */
    private static final int RECENT_EVENTS = 40;

    private final ArrayDeque<ReplicationSnapshot.Entry> recent = new ArrayDeque<>();
    /** 기록 시점의 master_repl_offset */
    private final LongSupplier offset;

    ReplicationEvents(LongSupplier offset) {
        this.offset = offset;
    }

    /** 복제 흐름 한 단계 */
    void add(String kind, String peer, String detail) {
        recent.addLast(new ReplicationSnapshot.Entry(System.currentTimeMillis(), kind, peer, detail,
                offset.getAsLong()));
        if (recent.size() > RECENT_EVENTS) {
            recent.removeFirst();
        }
    }

    List<ReplicationSnapshot.Entry> list() {
        return List.copyOf(recent);
    }
}

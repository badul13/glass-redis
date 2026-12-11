package glassredis.server;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayDeque;

/**
 * 아직 안 보낸 응답 - client 의 buf·reply 목록
 * 한도 없음 - client-output-buffer-limit normal 0 0 0
 * 조각을 이어 붙여 늘림 - 배열 하나를 키우면 복사하는 동안 메모리를 몇 배로 씀
 */
final class ReplyBuffer extends OutputStream {

    /** PROTO_REPLY_CHUNK_BYTES */
    private static final int CHUNK_SIZE = 16 * 1024;
    /** NET_MAX_WRITES_PER_EVENT - 한 클라이언트가 루프를 오래 붙잡지 않도록 */
    private static final int MAX_WRITES_PER_EVENT = 64 * 1024;

    /** 다 찬 조각 - 읽기 상태 */
    private final ArrayDeque<ByteBuffer> full = new ArrayDeque<>();
    /** 채우는 중인 마지막 조각 - 쓰기 상태 */
    private ByteBuffer tail = ByteBuffer.allocate(CHUNK_SIZE);

    boolean isEmpty() {
        return full.isEmpty() && tail.position() == 0;
    }

    @Override
    public void write(int b) {
        ensureRoom();
        tail.put((byte) b);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) {
        while (length > 0) {
            ensureRoom();
            int n = Math.min(length, tail.remaining());
            tail.put(bytes, offset, n);
            offset += n;
            length -= n;
        }
    }

    /** 최대 64KB 남짓 - 소켓 버퍼가 차면 거기까지 */
    void writeTo(WritableByteChannel channel) throws IOException {
        for (int written = 0; !full.isEmpty(); ) {
            ByteBuffer head = full.peek();
            written += channel.write(head);
            if (head.hasRemaining()) {
                return;
            }
            full.poll();
            if (written >= MAX_WRITES_PER_EVENT) {
                return;
            }
        }
        channel.write(tail.flip());
        tail.compact();
    }

    private void ensureRoom() {
        if (!tail.hasRemaining()) {
            full.add(tail.flip());
            tail = ByteBuffer.allocate(CHUNK_SIZE);
        }
    }
}

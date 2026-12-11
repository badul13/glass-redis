package glassredis.server;

import glassredis.command.Client;
import glassredis.observe.Event;
import glassredis.observe.EventBus;
import glassredis.replication.TcpOptions;
import glassredis.resp.RespValue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/**
 * 접속 받기와 모든 클라이언트의 소켓 입출력 - ae.c 의 파일 이벤트 + networking.c
 * 실행 스레드 전용, wakeup 만 아무 스레드에서나 - 기동 로딩 중에는 로딩 스레드가 대신 돌림
 */
final class Networking {

    /** MAX_ACCEPTS_PER_CALL */
    private static final int MAX_ACCEPTS_PER_CALL = 1000;
    /** PROTO_IOBUF_LEN - 소켓 read 1회 크기 */
    private static final int IO_BUFFER_SIZE = 16 * 1024;

    /**
     * 레플리카가 될 연결 - 블로킹 방식으로 이어 갈 재료
     *
     * @param reply SYNC·PSYNC 의 응답 - 거절이면 에러, 받아들였으면 NO_REPLY
     * @param rest  그 뒤에 이미 받은 바이트
     */
    record HandOff(Client client, String peer, RespValue reply, byte[] rest) {
    }

    private final CommandLoop commandLoop;
    private final EventBus events;
    private final Selector selector;
    /** 모든 클라이언트 공용 - 읽자마자 각자 버퍼로 옮김 */
    private final ByteBuffer readBuffer = ByteBuffer.allocateDirect(IO_BUFFER_SIZE);

    /** clients_pending_write */
    private final List<ClientConnection> pendingWrites = new ArrayList<>();

    private ServerSocketChannel listener;
    private Consumer<HandOff> replicas;
    private long nextClientId = 1;

    Networking(CommandLoop commandLoop, EventBus events) {
        this.commandLoop = commandLoop;
        this.events = events;
        try {
            this.selector = Selector.open();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 접속 받기 시작 - 실행 스레드가 돌기 전에
     *
     * @param listener 주소까지 묶인 상태
     * @param replicas SYNC·PSYNC 를 보낸 연결을 넘겨받는 쪽
     */
    void listen(ServerSocketChannel listener, Consumer<HandOff> replicas) throws IOException {
        this.listener = listener;
        this.replicas = replicas;
        listener.configureBlocking(false);
        listener.register(selector, SelectionKey.OP_ACCEPT);
    }

    /** 다른 스레드가 작업을 넣은 뒤 - 대기 중인 실행 스레드를 깨움 */
    void wakeup() {
        selector.wakeup();
    }

    /**
     * aeApiPoll
     *
     * @param wait 준비된 소켓이나 wakeup 까지 대기할지
     */
    void poll(boolean wait) throws IOException {
        if (wait) {
            selector.select();
        } else {
            selector.selectNow();
        }
    }

    /** poll 이 찾은 이벤트 처리 - 접속·읽기·쓰기 */
    void processEvents() {
        Iterator<SelectionKey> ready = selector.selectedKeys().iterator();
        while (ready.hasNext()) {
            SelectionKey key = ready.next();
            ready.remove();
            if (key.isValid()) {
                process(key);
            }
        }
    }

    private void process(SelectionKey key) {
        if (key.isAcceptable()) {
            accept();
            return;
        }
        ClientConnection connection = (ClientConnection) key.attachment();
        int ops = key.readyOps();
        // 쓰기 먼저 - 이번에 읽을 명령의 응답이 AOF fsync 전에 나가지 않도록 (AE_BARRIER)
        if ((ops & SelectionKey.OP_WRITE) != 0) {
            connection.onWritable();
        }
        if ((ops & SelectionKey.OP_READ) != 0 && !connection.isClosed()) {
            connection.onReadable(readBuffer);
        }
    }

    /** handleClientsWithPendingWrites */
    void flushReplies() {
        for (ClientConnection connection : pendingWrites) {
            connection.flushQueued();
        }
        pendingWrites.clear();
    }

    void queueWrite(ClientConnection connection) {
        pendingWrites.add(connection);
    }

    void handOff(HandOff handOff) {
        replicas.accept(handOff);
    }

    void closed(ClientConnection connection) {
        if (events.enabled()) {
            events.publish(new Event.ClientDisconnected(connection.id()));
        }
    }

    /** 모든 소켓 닫기 - 실행 스레드가 멈춘 뒤이거나 실행 스레드 자신 */
    void close() {
        if (!selector.isOpen()) {
            return;
        }
        selector.keys().forEach(key -> closeQuietly(key.channel()));
        try {
            // 닫은 채널은 셀렉터에서 빠져야 포트가 풀림
            selector.close();
        } catch (IOException ignored) {
            // 종료 중 - 알릴 곳 없음
        }
    }

    /** acceptTcpHandler */
    private void accept() {
        for (int i = 0; i < MAX_ACCEPTS_PER_CALL; i++) {
            SocketChannel channel;
            try {
                channel = listener.accept();
            } catch (IOException e) {
                System.err.println("[glass-redis] Accepting client connection: " + e.getMessage());
                return;
            }
            if (channel == null) {
                return;
            }
            try {
                connect(channel);
            } catch (IOException e) {
                // 받자마자 끊긴 연결
                closeQuietly(channel);
            }
        }
    }

    /** createClient */
    private void connect(SocketChannel channel) throws IOException {
        channel.configureBlocking(false);
        TcpOptions.apply(channel.socket());
        long id = nextClientId++;
        String peer = String.valueOf(channel.getRemoteAddress());
        Client client = new Client(id, channel.socket(), System.currentTimeMillis() / 1000);
        SelectionKey key = channel.register(selector, SelectionKey.OP_READ);
        key.attach(new ClientConnection(this, commandLoop, key, client, peer));
        if (events.enabled()) {
            events.publish(new Event.ClientConnected(id, peer));
        }
    }

    private static void closeQuietly(Channel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // 이미 끊김
        }
    }
}

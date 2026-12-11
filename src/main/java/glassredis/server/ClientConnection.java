package glassredis.server;

import glassredis.command.Client;
import glassredis.command.Command;
import glassredis.command.Errors;
import glassredis.command.impl.SyncCommand;
import glassredis.resp.RequestParser;
import glassredis.resp.RespProtocolException;
import glassredis.resp.RespValue;
import glassredis.resp.RespWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.List;

/**
 * 커넥션 하나 - 실행 스레드가 논블로킹으로 읽기·실행·쓰기 (networking.c 의 client)
 *
 * <pre>
 *   읽기 준비됨 ─▶ 해석 ─▶ 실행 ─▶ 응답 버퍼 ─▶ beforeSleep 에서 소켓으로, 다 못 쓰면 쓰기 준비될 때 이어서
 * </pre>
 */
final class ClientConnection {

    private final Networking networking;
    private final CommandLoop commandLoop;
    private final SocketChannel channel;
    private final SelectionKey key;
    private final Client client;
    /** 로그용 - 끊긴 뒤에는 주소 조회 불가 */
    private final String peer;

    private final RequestParser parser = new RequestParser();
    private final ReplyBuffer replies = new ReplyBuffer();
    private final RespWriter writer = new RespWriter(replies);

    /** CLIENT_CLOSE_AFTER_REPLY - 남은 응답만 쓰고 닫음 */
    private boolean closeAfterReply;
    /** CLIENT_PENDING_WRITE - beforeSleep 에서 쓸 목록에 있음 */
    private boolean writeQueued;
    /** CLIENT_BLOCKED - 보류한 명령, 없으면 null */
    private List<byte[]> postponed;
    private boolean closed;

    ClientConnection(Networking networking, CommandLoop commandLoop, SelectionKey key, Client client, String peer) {
        this.networking = networking;
        this.commandLoop = commandLoop;
        this.channel = (SocketChannel) key.channel();
        this.key = key;
        this.client = client;
        this.peer = peer;
    }

    long id() {
        return client.id();
    }

    boolean isClosed() {
        return closed;
    }

    /**
     * readQueryFromClient - 읽기 한 번, 들어온 명령 모두 실행
     *
     * @param shared 잠깐 빌려 쓰는 읽기 버퍼
     */
    void onReadable(ByteBuffer shared) {
        int read;
        try {
            read = channel.read(shared.clear());
        } catch (IOException e) {
            failed(e);
            return;
        }
        if (read == -1) {
            close();
            return;
        }
        client.touch(System.currentTimeMillis() / 1000);
        if (!closeAfterReply) {
            parser.feed(shared.flip());
            processInput();
        }
    }

    /** writeToClient - 소켓이 받는 만큼, 남으면 쓰기 준비를 기다림 (sendReplyToClient) */
    void onWritable() {
        try {
            replies.writeTo(channel);
        } catch (IOException e) {
            failed(e);
            return;
        }
        if (!replies.isEmpty()) {
            key.interestOpsOr(SelectionKey.OP_WRITE);
            return;
        }
        key.interestOpsAnd(~SelectionKey.OP_WRITE);
        if (writeQueued) {
            // writer 안에 새 응답 - 곧 beforeSleep 에서
            return;
        }
        client.pendingReplies(false);
        if (closeAfterReply) {
            close();
        }
    }

    /** handleClientsWithPendingWrites 의 클라이언트 하나 */
    void flushQueued() {
        writeQueued = false;
        if (closed) {
            return;
        }
        try {
            writer.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // 쓰기 준비를 이미 기다리는 중이면 그때 이어서
        if ((key.interestOps() & SelectionKey.OP_WRITE) == 0) {
            onWritable();
        }
    }

    /** processInputBuffer */
    private void processInput() {
        while (!closed && !closeAfterReply && postponed == null) {
            List<byte[]> argv;
            try {
                argv = parser.next();
            } catch (RespProtocolException e) {
                // 다음 명령 경계 불명 - 에러 응답 뒤 종료 (setProtocolError)
                reply(Errors.protocol(e.getMessage()));
                closeAfterReply = true;
                return;
            }
            if (argv == null) {
                return;
            }
            if (!argv.isEmpty()) {
                run(argv);
            }
        }
    }

    private void run(List<byte[]> argv) {
        Command command = commandLoop.find(argv.get(0));
        if (command instanceof SyncCommand && !client.hasPendingReplies() && !commandLoop.loading()) {
            becomeReplica(command, argv);
            return;
        }
        RespValue value = commandLoop.process(command, argv, client);
        if (value == CommandLoop.POSTPONED) {
            postponed = argv;
            commandLoop.postpone(this::resume);
            return;
        }
        reply(value);
        if (command != null && command.closesConnection()) {
            closeAfterReply = true;
        }
    }

    /** 이 명령까지 여기서 실행하고 연결은 블로킹 방식으로 넘김 */
    private void becomeReplica(Command command, List<byte[]> argv) {
        key.cancel();
        try {
            channel.configureBlocking(true);
        } catch (IOException e) {
            failed(e);
            return;
        }
        closed = true;
        RespValue reply = commandLoop.process(command, argv, client);
        networking.handOff(new Networking.HandOff(client, peer, reply, parser.takeRemaining()));
    }

    /** unblockClient - 보류한 명령부터 다시 */
    private void resume() {
        if (closed) {
            return;
        }
        List<byte[]> argv = postponed;
        postponed = null;
        run(argv);
        processInput();
    }

    private void reply(RespValue value) {
        if (value instanceof RespValue.NoReply) {
            return;
        }
        try {
            writer.write(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        client.pendingReplies(true);
        if (!writeQueued) {
            writeQueued = true;
            networking.queueWrite(this);
        }
    }

    /** 갑작스런 끊김은 흔한 일 - 경고 대신 일반 로그 */
    private void failed(IOException e) {
        System.out.println("[glass-redis] 커넥션 " + client.id() + " (" + peer + ") 입출력 종료: " + e.getMessage());
        close();
    }

    /** freeClient */
    private void close() {
        closed = true;
        key.cancel();
        try {
            channel.close();
        } catch (IOException ignored) {
            // 이미 끊김
        }
        networking.closed(this);
    }
}

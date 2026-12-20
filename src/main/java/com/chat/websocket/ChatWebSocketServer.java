package com.chat.websocket;

import com.chat.config.ProjectConfig;
import com.chat.protocol.ChatMessage;
import com.chat.server.*;
import com.chat.server.router.MessageRouter;
import com.chat.util.ErrorCode;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Logger;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

public final class ChatWebSocketServer extends WebSocketServer {
    private static final Logger LOG = Logger.getLogger(ChatWebSocketServer.class.getName());
    private final RequestGate gate;
    private final CompletableFuture<Void> started = new CompletableFuture<>();
    private final int capacity = Math.max(1, ProjectConfig.getInt("chat.server.ws.maxConnections", 200));
    private final java.util.concurrent.atomic.LongAdder capacityRefusals = new java.util.concurrent.atomic.LongAdder();
    private final Map<WebSocket, ScheduledFuture<?>> handshakes = new ConcurrentHashMap<>();
    private final ExecutorService cleanup = new ThreadPoolExecutor(1, 3, 20, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), job -> {
                Thread t = new Thread(job, "chat-disconnect");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.CallerRunsPolicy());

    public ChatWebSocketServer(int port) { this(port, new RequestGate(true)); }

    public ChatWebSocketServer(int port, RequestGate gate) {
        super(new InetSocketAddress("127.0.0.1", port), 6,
                List.of(new Draft_6455(Collections.emptyList(), JsonCodec.MAX_INPUT)));
        this.gate = gate;
        setConnectionLostTimeout(Math.max(15, ProjectConfig.heartbeatIntervalSeconds() * 2));
        setReuseAddr(true);
    }

    @Override protected void allocateBuffers(WebSocket socket) throws InterruptedException {
        super.allocateBuffers(socket);
        if (handshakes.size() + getConnections().size() >= capacity) {
            capacityRefusals.increment();
            socket.closeConnection(1013, "busy");
            return;
        }
        handshakes.put(socket, Outbound.deadline(() -> {
            if (handshakes.remove(socket) != null && !socket.isOpen()) socket.closeConnection(1008, "deadline");
        }, Math.max(200, ProjectConfig.getInt("chat.server.handshakeMillis", 5000))));
    }

    private void clearDeadline(WebSocket socket) {
        ScheduledFuture<?> handle = handshakes.remove(socket);
        if (handle != null) handle.cancel(false);
    }

    @Override protected void releaseBuffers(WebSocket socket) throws InterruptedException {
        clearDeadline(socket);
        super.releaseBuffers(socket);
    }

    @Override public void onStart() { started.complete(null); }

    public void awaitReady() throws Exception { started.get(8, TimeUnit.SECONDS); }

    @Override public void onOpen(WebSocket socket, ClientHandshake handshake) {
        clearDeadline(socket);
        String origin = handshake.getFieldValue("Origin");
        InetSocketAddress peer = socket.getRemoteSocketAddress();
        String source = HandshakeSource.resolve(peer == null ? null : peer.getAddress(), handshake);
        if (source == null || !gate.accepting() || !ProjectConfig.allowedOrigins().contains(origin)) {
            socket.close(1008, "origin or capacity");
            return;
        }
        if (getConnections().size() > capacity) {
            capacityRefusals.increment();
            socket.close(1013, "busy");
            return;
        }
        socket.setAttachment(new WebSocketSession(socket, source));
    }

    @Override public void onMessage(WebSocket socket, ByteBuffer binary) {
        socket.close(1003, "text only");
    }

    @Override public void onMessage(WebSocket socket, String text) {
        WebSocketSession session = socket.getAttachment();
        if (session == null || !gate.accepting()) return;
        ChannelContext c = session.getContext();
        ChatMessage frame = JsonCodec.toChatMessage(text);
        if (frame == null || frame.getType() == null) {
            if (RateLimiter.getInstance().tryAcquire(c)) Reply.error(c, ErrorCode.INVALID_REQUEST, "消息格式不正确");
            else session.close();
            return;
        }
        ChannelContext.bind(c);
        try { gate.dispatch(() -> MessageRouter.getInstance().route(frame)); }
        finally { ChannelContext.unbind(); }
    }

    @Override public void onClose(WebSocket socket, int code, String reason, boolean remote) {
        clearDeadline(socket);
        WebSocketSession session = socket.getAttachment();
        if (session == null) return;
        ChannelContext c = session.getContext();
        c.finish();
        session.close();
        cleanup.execute(() -> SessionManager.getInstance().disconnected(c));
    }

    @Override public void onError(WebSocket socket, Exception error) {
        if (!started.isDone() && socket == null) started.completeExceptionally(error);
        LOG.fine("websocket error " + error.getClass().getSimpleName());
    }

    public long capacityRefusals() { return capacityRefusals.sum(); }
    public int pendingHandshakes() { return handshakes.size(); }

    public void shutdown() throws InterruptedException {
        try {
            for (WebSocket pending : handshakes.keySet()) pending.closeConnection(1001, "shutdown");
            stop(1500);
        } finally {
            cleanup.shutdown();
            if (!cleanup.awaitTermination(3, TimeUnit.SECONDS)) cleanup.shutdownNow();
        }
    }
}

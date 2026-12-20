package com.chat.server;

import com.chat.config.ProjectConfig;
import com.chat.protocol.NativeFrames;
import com.chat.server.router.MessageRouter;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ClientHandler implements Runnable {
    private final Socket socket;
    private final RequestGate gate;
    private final long accepted = System.nanoTime();

    public ClientHandler(Socket socket) { this(socket, new RequestGate(true)); }
    ClientHandler(Socket socket, RequestGate gate) {
        this.socket = socket;
        this.gate = gate;
    }

    private long remaining(int millis) {
        return Math.max(1, millis - (System.nanoTime() - accepted) / 1_000_000);
    }

    private void abort() {
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public void run() {
        int handshake = Math.max(200, ProjectConfig.getInt("chat.server.handshakeMillis", 5000));
        AtomicBoolean waiting = new AtomicBoolean(true);
        ScheduledFuture<?> header = Outbound.deadline(() -> {
            if (waiting.compareAndSet(true, false)) abort();
        }, remaining(handshake));
        ScheduledFuture<?> auth = null;
        ChannelContext context = null;
        SocketSession session = null;
        boolean flushedExit = false;
        try {
            socket.setSoTimeout(handshake);
            socket.setTcpNoDelay(true);
            session = new SocketSession(socket);
            NativeFrames input = new NativeFrames(socket.getInputStream(), NativeFrames.CLIENT_LIMIT);
            if (!waiting.compareAndSet(true, false)) return;
            header.cancel(false);
            socket.setSoTimeout(ProjectConfig.socketReadTimeoutSeconds() * 1000);
            ChannelContext c = new ChannelContext(session, socket.getInetAddress().getHostAddress());
            context = c;
            ChannelContext.bind(c);
            auth = Outbound.deadline(() -> {
                if (c.expireAnonymous()) abort();
            }, remaining(Math.max(500, ProjectConfig.getInt("chat.server.authMillis", 60000))));
            while (!c.isClosed()) {
                com.chat.protocol.ChatMessage message = input.next();
                if (!gate.dispatch(() -> MessageRouter.getInstance().route(message))) {
                    session.finish();
                    break;
                }
            }
            flushedExit = true;
        } catch (IOException | ClassNotFoundException | RuntimeException ignored) {
            // Do not log untrusted stream content.
        } finally {
            header.cancel(false);
            if (auth != null) auth.cancel(false);
            try {
                if (session == null) abort();
                else if (!flushedExit) session.close();
                SessionManager.getInstance().disconnected(context);
            } finally { ChannelContext.unbind(); }
        }
    }
}

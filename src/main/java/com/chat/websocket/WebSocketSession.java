package com.chat.websocket;

import com.chat.config.ProjectConfig;
import com.chat.protocol.ChatMessage;
import com.chat.server.*;
import org.java_websocket.WebSocket;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.util.concurrent.ScheduledFuture;

public final class WebSocketSession extends Outbound {
    private final WebSocket socket;
    private final ChannelContext context;
    private final ScheduledFuture<?> expiry;

    WebSocketSession(WebSocket socket, String source) {
        this.socket = socket;
        this.context = new ChannelContext(this, source);
        expiry = deadline(() -> {
            if (context.expireAnonymous()) close();
        }, Math.max(500, ProjectConfig.getInt("chat.server.authMillis", 60000)));
    }

    public ChannelContext getContext() { return context; }
    @Override protected Packet encode(ChatMessage frame) throws IOException {
        if (!socket.isOpen()) throw new IOException("closed");
        String text = JsonCodec.toJson(frame);
        return new Packet(text.getBytes(StandardCharsets.UTF_8).length + 14, () -> socket.send(text));
    }
    @Override protected boolean asynchronous() { return true; }
    @Override protected boolean buffered() { return socket.hasBufferedData(); }
    @Override protected void disconnect(boolean graceful) {
        expiry.cancel(false);
        if (!socket.isClosed()) {
            if (graceful) socket.close(1000, "signed out");
            else socket.closeConnection(1013, "synchronize");
        }
    }
    @Override public void replaced() {
        socket.close(4001, "session replaced");
        expiry.cancel(false);
    }
}

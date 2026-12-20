package com.chat.server;

import com.chat.protocol.ChatMessage;
import java.io.*;
import java.net.Socket;

public final class SocketSession extends Outbound {
    private final Socket socket;
    private final OutputStream output;

    public SocketSession(Socket socket) throws IOException {
        this.socket = socket;
        output = socket.getOutputStream();
        // A single stream header. Each separately encoded message starts with TC_RESET.
        new ObjectOutputStream(output).flush();
    }

    @Override
    protected Packet encode(ChatMessage frame) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        ObjectOutputStream encoder = new ObjectOutputStream(data);
        encoder.reset();
        encoder.writeObject(frame);
        encoder.flush();
        byte[] bytes = data.toByteArray();
        int header = 4;
        return new Packet(bytes.length - header, () -> {
            output.write(bytes, header, bytes.length - header);
            output.flush();
        });
    }

    @Override
    protected void disconnect(boolean graceful) {
        try { socket.close(); } catch (IOException ignored) {}
    }
}

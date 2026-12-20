package com.chat.client;

import com.chat.protocol.ChatMessage;
import com.chat.protocol.NativeFrames;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;

public final class ChatClient implements AutoCloseable {
    private final Socket socket = new Socket();
    private final ObjectOutputStream out;
    private final NativeFrames in;
    private final BlockingQueue<ChatMessage> received = new ArrayBlockingQueue<>(256);
    private final ChatMessage end = new ChatMessage();
    private volatile String reason;

    public ChatClient(String host, int port) throws IOException {
        try {
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setSoTimeout(5000);
            out = new ObjectOutputStream(socket.getOutputStream());
            out.flush();
            in = new NativeFrames(socket.getInputStream(), NativeFrames.SERVER_LIMIT);
            socket.setSoTimeout(120000);
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
        Thread reader = new Thread(this::readLoop, "chat-client-reader");
        reader.setDaemon(true);
        reader.start();
    }

    public void send(ChatMessage message) throws IOException {
        synchronized (out) {
            if (!isRunning()) throw new EOFException("连接已关闭");
            out.reset();
            out.writeObject(message);
            out.flush();
        }
    }

    public boolean isRunning() { return reason == null; }
    public boolean hasMessages() { return !received.isEmpty(); }
    public String endReason() { return reason; }

    public ChatMessage receive(long timeoutMillis) {
        if (!isRunning() && received.isEmpty()) return null;
        try {
            ChatMessage next = received.poll(timeoutMillis, TimeUnit.MILLISECONDS);
            return next == end ? null : next;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private void readLoop() {
        try {
            while (isRunning()) {
                if (!received.offer(in.next())) { stop("接收队列已满，请重连核对历史"); break; }
            }
        } catch (IOException | ClassNotFoundException | RuntimeException e) {
            stop("连接已断开");
        }
    }

    private synchronized void stop(String message) {
        if (reason != null) return;
        reason = message;
        try { socket.close(); } catch (IOException ignored) {}
        received.offer(end);
    }

    @Override public void close() { stop("本地已关闭"); }
}

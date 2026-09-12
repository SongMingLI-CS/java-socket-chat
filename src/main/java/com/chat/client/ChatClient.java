package com.chat.client;

import com.chat.protocol.ChatMessage;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 聊天客户端网络核心（ChatClient）。
 *
 * <p>封装与服务器的 Socket 连接：建立对象流、发送消息、异步接收消息。
 * 可被控制台客户端、Swing 客户端复用，也可用于自动化测试。</p>
 *
 * <p><b>对象流顺序：</b>构造时先创建 {@link ObjectOutputStream} 并立即 {@code flush()}，
 * 再创建 {@link ObjectInputStream}，与服务器端 {@code ClientHandler} 保持一致，避免死锁。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class ChatClient implements AutoCloseable {

    private final Socket socket;

    private final ObjectOutputStream out;

    private final ObjectInputStream in;

    /** 接收队列：读线程将收到的消息放入，主线程通过 {@link #receive} 取出。 */
    private final BlockingQueue<ChatMessage> receivedQueue = new LinkedBlockingQueue<>();

    private volatile boolean running = true;

    /**
     * 连接服务器并建立对象流。
     *
     * @param host 服务器地址
     * @param port 服务器端口
     * @throws IOException 连接失败时抛出
     */
    public ChatClient(String host, int port) throws IOException {
        this.socket = new Socket(host, port);
        // 先建输出流并 flush，再建输入流（防止与对端互等流头）
        this.out = new ObjectOutputStream(socket.getOutputStream());
        out.flush();
        this.in = new ObjectInputStream(socket.getInputStream());
        startReader();
    }

    /**
     * 发送一条消息。
     *
     * @param message 消息对象
     * @throws IOException 写出失败时抛出
     */
    public void send(ChatMessage message) throws IOException {
        synchronized (out) {
            out.writeObject(message);
            out.flush();
        }
    }

    /**
     * 阻塞式接收一条消息（带超时）。
     *
     * @param timeoutMillis 超时毫秒数
     * @return 收到的消息；超时或中断返回 {@code null}
     */
    public ChatMessage receive(long timeoutMillis) {
        try {
            return receivedQueue.poll(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * 启动后台读线程，持续将收到的消息放入队列。
     */
    private void startReader() {
        Thread reader = new Thread(() -> {
            while (running) {
                try {
                    ChatMessage message = (ChatMessage) in.readObject();
                    receivedQueue.offer(message);
                } catch (IOException | ClassNotFoundException e) {
                    // 连接断开或反序列化失败，退出读循环
                    break;
                }
            }
        }, "chat-client-reader");
        reader.setDaemon(true);
        reader.start();
    }

    @Override
    public void close() {
        running = false;
        try {
            socket.close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}

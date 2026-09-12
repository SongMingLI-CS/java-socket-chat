package com.chat.server;

import com.chat.protocol.ChatMessage;

import java.io.IOException;
import java.io.ObjectOutputStream;

/**
 * 基于 Java 原生对象序列化的 Socket 会话（SocketSession）。
 *
 * <p>包装一条 TCP 连接的 {@link ObjectOutputStream}，实现 {@link Session} 接口，
 * 供控制台客户端（{@code ChatClient}）接入使用。{@link ObjectOutputStream}
 * 非线程安全，故在 {@link #send} 内对输出流加锁，保证同一连接的写入串行化。</p>
 *
 * @author java-socket-chat
 * @since 1.1.0
 */
public class SocketSession implements Session {

    /** 底层输出流。 */
    private final ObjectOutputStream out;

    /**
     * 构造 Socket 会话。
     *
     * @param out 已创建好（且已写出流头）的输出流
     */
    public SocketSession(ObjectOutputStream out) {
        this.out = out;
    }

    @Override
    public void send(ChatMessage message) throws IOException {
        synchronized (out) {
            out.writeObject(message);
            out.flush();
        }
    }

    @Override
    public void close() {
        try {
            out.close();
        } catch (IOException ignored) {
            // 关闭失败忽略，连接已不可用
        }
    }
}

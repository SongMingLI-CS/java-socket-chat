package com.chat.server;

import com.chat.protocol.ChatMessage;

import java.io.IOException;

/**
 * 传输会话抽象（Session）。
 *
 * <p>屏蔽底层传输差异：一条会话既可以是对原生 Socket 的封装（{@link SocketSession}），
 * 也可以是对 WebSocket 连接的封装（{@code com.chat.websocket.WebSocketSession}）。
 * {@link SessionManager} 只面向本接口编程，从而让同一套业务处理器（登录、私聊等）
 * 无需改动即可同时服务于控制台客户端与浏览器客户端。</p>
 *
 * @author java-socket-chat
 * @since 1.1.0
 */
public interface Session {

    /**
     * 向该会话发送一条消息。
     *
     * @param message 待发送的消息
     * @throws IOException 发送失败（连接已断开等）时抛出
     */
    void send(ChatMessage message) throws IOException;

    /**
     * 关闭该会话（释放底层连接资源）。
     */
    void close();

    default void replaced() { close(); }
    default void finish() { close(); }
}

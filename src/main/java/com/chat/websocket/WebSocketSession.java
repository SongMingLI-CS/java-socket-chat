package com.chat.websocket;

import com.chat.protocol.ChatMessage;
import com.chat.server.ChannelContext;
import com.chat.server.Session;
import org.java_websocket.WebSocket;

import java.io.IOException;

/**
 * WebSocket 会话（WebSocketSession）。
 *
 * <p>包装一条浏览器 WebSocket 连接，实现 {@link com.chat.server.Session} 接口。
 * 发送时将 {@link ChatMessage} 序列化为 JSON 文本帧；同时持有一个
 * {@link ChannelContext}，供业务处理器通过 {@code ChannelContext.current()} 回填身份。</p>
 *
 * @author java-socket-chat
 * @since 1.1.0
 */
public class WebSocketSession implements Session {

    /** 底层 WebSocket 连接。 */
    private final WebSocket ws;

    /** 该会话对应的连接上下文。 */
    private final ChannelContext context = new ChannelContext(this);

    /**
     * 构造 WebSocket 会话。
     *
     * @param ws 已建立的 WebSocket 连接
     */
    public WebSocketSession(WebSocket ws) {
        this.ws = ws;
    }

    /**
     * 获取该会话的连接上下文（供绑定 ThreadLocal）。
     *
     * @return 连接上下文
     */
    public ChannelContext getContext() {
        return context;
    }

    @Override
    public void send(ChatMessage message) throws IOException {
        if (!ws.isOpen()) {
            throw new IOException("WebSocket 连接已关闭");
        }
        ws.send(JsonCodec.toJson(message));
    }

    @Override
    public void close() {
        ws.close();
    }
}

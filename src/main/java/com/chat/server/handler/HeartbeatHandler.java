package com.chat.server.handler;

import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.google.gson.JsonObject;

/**
 * 心跳处理器（HeartbeatHandler）。
 *
 * <p>协议里早已定义 {@link MessageType#HEARTBEAT}，但改造前<b>没有任何处理器</b>注册它：
 * 客户端发来的心跳会走到 {@code MessageRouter} 的「未找到处理器」分支，
 * 被记一条 warning 后直接丢弃。结果是长连接在 NAT / 代理设备的空闲超时下
 * 被静默切断，而服务端直到尝试写消息才会发现异常——表现为「消息发出去但对方没收」。</p>
 *
 * <p>本处理器补上另一半：收到心跳立即回 {@link MessageType#HEARTBEAT_RESP}，
 * 客户端据此确认链路存活；服务端侧也会因为持续收到数据而不会误判空闲。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.HEARTBEAT)
public class HeartbeatHandler implements MessageProcessor {

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("serverTime", System.currentTimeMillis());
        payload.addProperty("online", context.isLoggedIn());
        payload.addProperty("onlineCount", sessionManager.getOnlineCount());
        Reply.send(context, MessageType.HEARTBEAT_RESP, context.getCurrentUserId(), payload);
    }
}

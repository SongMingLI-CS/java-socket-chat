package com.chat.server.handler;

import com.chat.dao.MessageDao;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonObject;

/**
 * 已读上报处理器（MessageReadHandler）。
 *
 * <p>处理 {@code MSG_READ_REQ}：客户端打开会话后上报「已读到哪一条」，
 * 服务端把该会话中 {@code msg_id <= lastMsgId} 且未读的消息标记为已读。</p>
 *
 * <p>请求载荷：{@code {"peerId":"10002","lastMsgId":123}}</p>
 *
 * <p>为什么必须由客户端主动上报，而不是服务端「转发即已读」？因为「送达」与
 * 「阅读」是两件事：对端可能只是登录着但并未打开会话。未读角标必须反映后者，
 * 否则用户会把「其实没看过」的消息误判为已读，进而漏掉重要信息。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.MSG_READ_REQ)
public class MessageReadHandler implements MessageProcessor {

    private final MessageDao messageDao = new MessageDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.MSG_READ_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String peerId = Json.readString(request, "peerId", null);
        Long lastMsgId = Json.readLong(request, "lastMsgId", null);
        if (peerId == null || peerId.trim().isEmpty() || lastMsgId == null) {
            Reply.failure(context, MessageType.MSG_READ_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "缺少会话对象或消息位点");
            return;
        }

        // SQL 中固定带上 to_id = 当前用户，确保只能标记「别人发给我的」消息，
        // 无法通过伪造 peerId 去改动他人数据
        int updated = messageDao.markRead(me, peerId.trim(), lastMsgId);

        JsonObject payload = new JsonObject();
        payload.addProperty("peerId", peerId.trim());
        payload.addProperty("lastMsgId", lastMsgId);
        payload.addProperty("updated", updated);
        payload.addProperty("unreadTotal", messageDao.countUnreadTotal(me));
        Reply.success(context, MessageType.MSG_READ_RESP, me, payload);
    }
}

package com.chat.server.handler;

import com.chat.dao.MessageDao;
import com.chat.entity.Message;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 历史消息处理器（ChatHistoryHandler）。
 *
 * <p>处理 {@code CHAT_HISTORY_REQ}：按<b>游标分页</b>返回会话历史。
 * 请求载荷：</p>
 * <pre>{@code
 * { "peerId": "10002", "beforeMsgId": 123, "limit": 30 }
 * }</pre>
 * <p>{@code beforeMsgId} 为空表示取最新一页；客户端向上滚动时把当前最早一条
 * 的 {@code msgId} 作为下一次的游标，即可实现「无限上翻历史」而不需要
 * {@code OFFSET}（深分页不退化，见 {@link MessageDao#findHistory}）。</p>
 *
 * <p>群聊历史通过 {@code group: true} 区分：此时 {@code peerId} 是群号，
 * 走 {@link MessageDao#findGroupHistory}。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.CHAT_HISTORY_REQ)
public class ChatHistoryHandler implements MessageProcessor {

    /** 一次最多返回多少条，防止客户端用超大 limit 拖垮数据库。 */
    private static final int MAX_LIMIT = 100;

    private final MessageDao messageDao = new MessageDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.CHAT_HISTORY_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String peerId = Json.readString(request, "peerId", null);
        if (peerId == null || peerId.trim().isEmpty()) {
            Reply.failure(context, MessageType.CHAT_HISTORY_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "缺少会话对象");
            return;
        }
        peerId = peerId.trim();
        Long beforeMsgId = Json.readLong(request, "beforeMsgId", null);
        Integer limitRaw = Json.readLong(request, "limit", null) == null
                ? null : Json.readLong(request, "limit", null).intValue();
        int limit = limitRaw == null ? MessageDao.DEFAULT_PAGE_SIZE : Math.min(limitRaw, MAX_LIMIT);
        boolean group = Json.readBoolean(request, "group", false);

        List<Message> messages;
        if (group) {
            long groupId;
            try {
                groupId = Long.parseLong(peerId);
            } catch (NumberFormatException e) {
                Reply.failure(context, MessageType.CHAT_HISTORY_RESP, me,
                        ErrorCode.VALIDATION_FAILED, "群号格式非法");
                return;
            }
            messages = messageDao.findGroupHistory(groupId, beforeMsgId, limit);
        } else {
            messages = messageDao.findHistory(me, peerId, beforeMsgId, limit);
        }

        JsonArray array = new JsonArray();
        for (Message item : messages) {
            array.add(toJson(item));
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("peerId", peerId);
        payload.addProperty("group", group);
        payload.addProperty("limit", limit);
        // 本页是否还有更早的消息：取到满页即认为可能还有，客户端据此决定是否继续上翻
        payload.addProperty("hasMore", messages.size() >= limit);
        payload.add("messages", array);
        Reply.success(context, MessageType.CHAT_HISTORY_RESP, me, payload);
    }

    /**
     * 消息实体 → JSON（时间统一转毫秒时间戳，前端可直接用 {@code new Date()} 渲染）。
     *
     * @param item 消息
     * @return JSON 对象
     */
    private JsonObject toJson(Message item) {
        JsonObject json = new JsonObject();
        json.addProperty("msgId", item.getMsgId());
        json.addProperty("fromId", item.getFromId());
        json.addProperty("toId", item.getToId());
        json.addProperty("content", item.getContent());
        json.addProperty("clientMsgId", item.getClientMsgId());
        json.addProperty("msgType", item.getMsgType());
        json.addProperty("read", item.isRead());
        json.addProperty("timestamp", toEpochMillis(item.getSendTime()));
        return json;
    }

    /**
     * {@link LocalDateTime} → 毫秒时间戳。
     *
     * @param time 本地时间
     * @return 毫秒时间戳
     */
    static long toEpochMillis(LocalDateTime time) {
        return time == null
                ? System.currentTimeMillis()
                : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}

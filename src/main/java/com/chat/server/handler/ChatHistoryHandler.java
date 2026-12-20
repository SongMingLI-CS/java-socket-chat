package com.chat.server.handler;

import com.chat.dao.*;
import com.chat.entity.*;
import com.chat.protocol.*;
import com.chat.server.*;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

@MessageHandler(type = MessageType.CHAT_HISTORY_REQ)
public final class ChatHistoryHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject request = Json.parseObject(frame.getContentAsString());
        boolean group = Json.readBoolean(request, "group", false);
        String peer = MessageDao.peer(Json.readString(request, "peerId", null), group);
        Long before = cursor(request, "beforeMsgId");
        Long after = cursor(request, "afterMsgId");
        Long size = cursor(request, "limit");
        int limit = size == null || size < 1 ? MessageDao.DEFAULT_PAGE_SIZE :
                (int) Math.min(MessageDao.MAX_PAGE_SIZE, size);
        MessageDao.Page page = new MessageDao().page(me, peer, group, before, after, limit);
        JsonArray messages = new JsonArray();
        for (Message item : page.items) messages.add(describe(item));
        JsonObject result = new JsonObject();
        result.addProperty("peerId", peer);
        result.addProperty("group", group);
        result.addProperty("limit", limit);
        result.addProperty("hasMore", page.more);
        result.addProperty("firstUnreadId", page.firstUnread);
        result.addProperty("direction", after == null ? "older" : "newer");
        result.add("messages", messages);
        Reply.success(c, MessageType.CHAT_HISTORY_RESP, me, result);
    }

    private static Long cursor(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) return null;
        Long value = Json.readLong(o, key, null);
        if (value == null || value < 0) throw new ValidationException(ErrorCode.INVALID_REQUEST, "游标格式错误");
        return value;
    }

    static JsonObject describe(Message m) {
        JsonObject o = new JsonObject();
        o.addProperty("msgId", m.getMsgId());
        o.addProperty("fromId", m.getFromId());
        o.addProperty("toId", m.getToId());
        o.addProperty("content", m.getContent());
        o.addProperty("clientMsgId", m.getClientMsgId());
        o.addProperty("msgType", m.getMsgType());
        o.addProperty("read", m.isRead());
        o.addProperty("timestamp", toEpochMillis(m.getSendTime()));
        return o;
    }

    static long toEpochMillis(java.time.LocalDateTime time) {
        return time == null ? 0 : time.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}

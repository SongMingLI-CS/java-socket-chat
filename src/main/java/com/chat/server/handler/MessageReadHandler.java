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

@MessageHandler(type = MessageType.MSG_READ_REQ)
public final class MessageReadHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject request = Json.parseObject(frame.getContentAsString());
        boolean group = Json.readBoolean(request, "group", false);
        String peer = MessageDao.peer(Json.readString(request, "peerId", null), group);
        long marker = Json.readLong(request, "lastMsgId", 0L);
        int updated = new MessageDao().markRead(me, peer, group, marker);
        JsonObject response = new JsonObject();
        response.addProperty("peerId", peer);
        response.addProperty("group", group);
        response.addProperty("lastMsgId", marker);
        response.addProperty("updated", updated);
        Reply.success(c, MessageType.MSG_READ_RESP, me, response);
    }
}

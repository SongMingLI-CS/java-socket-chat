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

@MessageHandler(type = MessageType.MSG_STATUS_REQ)
public final class MessageStatusHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject request = Json.parseObject(frame.getContentAsString());
        String key = Validator.checkClientMsgId(Json.readString(request, "clientMsgId", null));
        Validator.requireText(key, "原发送编号");
        Message saved = new MessageDao().status(me, key);
        JsonObject response = new JsonObject();
        response.addProperty("clientMsgId", key);
        response.addProperty("found", saved != null);
        if (saved != null) response.add("message", ChatHistoryHandler.describe(saved));
        Reply.success(c, MessageType.MSG_STATUS_RESP, me, response);
    }
}

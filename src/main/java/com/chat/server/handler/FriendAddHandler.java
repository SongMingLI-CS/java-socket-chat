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

@MessageHandler(type = MessageType.FRIEND_ADD_REQ)
public final class FriendAddHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        add(frame, sessions, c, me, MessageType.FRIEND_ADD_RESP);
    }

    static void add(ChatMessage frame, SessionManager sessions, ChannelContext c, String me, MessageType type) {
        JsonObject req = Json.parseObject(frame.getContentAsString());
        FriendRequest request = new FriendRequest();
        request.setFromId(me);
        request.setToId(Validator.requireQqId(Json.readString(req, "qqId", null)));
        request.setNote(Validator.singleLine(Json.readString(req, "message", ""), 120, "好友验证信息", false));
        long id = new FriendRequestDao().create(request);
        JsonObject result = new JsonObject();
        result.addProperty("qqId", request.getToId());
        result.addProperty("requestId", id);
        result.addProperty("message", "好友申请已发送，等待对方同意");
        Reply.success(c, type, me, result);
        JsonObject note = new JsonObject();
        note.addProperty("requestId", id);
        note.addProperty("fromId", me);
        note.addProperty("fromNickname", c.getNickname());
        note.addProperty("note", request.getNote());
        sessions.sendToUser(request.getToId(), ChatMessage.builder().type(MessageType.FRIEND_REQ_NOTIFY)
                .senderId(me).receiverId(request.getToId()).content(note.toString()).build());
    }

    static void refresh(SessionManager sessions, String user, String action) {
        sessions.sendToUser(user, ChatMessage.builder().type(MessageType.FRIEND_UPDATE)
                .senderId(Reply.SYSTEM_SENDER).receiverId(user).content(Json.toJson(Map.of("action", action))).build());
    }
}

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

@MessageHandler(type = MessageType.GROUP_CREATE_REQ)
public final class GroupCreateHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject req = Json.parseObject(frame.getContentAsString());
        String name = Validator.singleLine(Json.readString(req, "name", null), Validator.MAX_GROUP_NAME_LENGTH, "群名称", true);
        if (!req.has("members") || !req.get("members").isJsonArray())
            throw new ValidationException(ErrorCode.INVALID_REQUEST, "请选择群成员");
        List<String> people = new ArrayList<>();
        for (com.google.gson.JsonElement item : req.getAsJsonArray("members")) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
                throw new ValidationException(ErrorCode.INVALID_REQUEST, "成员账号必须是文本");
            people.add(item.getAsString());
        }
        ChatGroupDao.Creation result = new ChatGroupDao().create(name, me, people, frame.getClientMsgId());
        JsonObject payload = new JsonObject();
        payload.addProperty("groupId", result.id);
        payload.addProperty("name", name);
        payload.addProperty("memberCount", result.members.size());
        payload.addProperty("replayed", !result.created);
        payload.add("members", Json.GSON.toJsonTree(result.members));
        Reply.success(c, MessageType.GROUP_CREATE_RESP, me, payload);
        if (!result.created) return;
        for (String member : result.members) {
            if (!member.equals(me)) FriendAddHandler.refresh(sessions, member, "group-created");
        }
    }
}

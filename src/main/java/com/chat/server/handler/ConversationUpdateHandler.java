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

@MessageHandler(type = MessageType.CONV_UPDATE_REQ)
public final class ConversationUpdateHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject input = Json.parseObject(frame.getContentAsString());
        boolean group = Json.readBoolean(input, "group", false);
        String peer = MessageDao.peer(Json.readString(input, "peerId", null), group);
        String action = Json.readString(input, "action", "").toLowerCase(Locale.ROOT);
        Boolean pin = null, hide = null, mute = null;
        switch (action) {
            case "pin": case "unpin": pin = action.equals("pin"); break;
            case "hide": case "unhide": hide = action.equals("hide"); break;
            case "mute": case "unmute": mute = action.equals("mute"); break;
            default: throw new ValidationException(ErrorCode.INVALID_REQUEST, "不支持的会话操作");
        }
        new ConversationStateDao().apply(me, peer, group, pin, hide, mute);
        JsonObject result = new JsonObject();
        result.addProperty("peerId", peer);
        result.addProperty("group", group);
        result.addProperty("action", action);
        Reply.success(c, MessageType.CONV_UPDATE_RESP, me, result);
    }
}

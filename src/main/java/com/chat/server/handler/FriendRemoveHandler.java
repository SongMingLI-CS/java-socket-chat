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

@MessageHandler(type = MessageType.FRIEND_REMOVE_REQ)
public final class FriendRemoveHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject req = Json.parseObject(frame.getContentAsString());
        String peer = Validator.requireQqId(Json.readString(req, "qqId", null));
        boolean removed = new FriendDao().removeFriendship(me, peer);
        JsonObject result = new JsonObject();
        result.addProperty("qqId", peer);
        result.addProperty("removed", removed);
        Reply.success(c, MessageType.FRIEND_REMOVE_RESP, me, result);
        if (removed) FriendAddHandler.refresh(sessions, peer, "refresh");
    }
}

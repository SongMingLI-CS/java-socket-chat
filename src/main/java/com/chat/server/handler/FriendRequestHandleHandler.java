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

@MessageHandler(type = MessageType.FRIEND_REQ_HANDLE)
public final class FriendRequestHandleHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject req = Json.parseObject(frame.getContentAsString());
        Long id = Json.readLong(req, "requestId", null);
        if (id == null || !req.has("accept") || !req.get("accept").isJsonPrimitive()
                || !req.getAsJsonPrimitive("accept").isBoolean())
            throw new ValidationException(ErrorCode.INVALID_REQUEST, "请选择同意或拒绝");
        boolean accept = req.get("accept").getAsBoolean();
        FriendRequestDao.Decision result = new FriendRequestDao().decide(id, me, accept);
        JsonObject response = new JsonObject();
        response.addProperty("requestId", id);
        response.addProperty("accepted", accept);
        response.addProperty("peerId", result.peer);
        response.addProperty("friendshipCreated", result.changed && result.friends);
        response.addProperty("friends", result.friends);
        response.addProperty("replayed", !result.changed);
        Reply.success(c, MessageType.FRIEND_REQ_HANDLE_RESP, me, response);
        if (result.changed) FriendAddHandler.refresh(sessions, result.peer, "refresh");
    }
}

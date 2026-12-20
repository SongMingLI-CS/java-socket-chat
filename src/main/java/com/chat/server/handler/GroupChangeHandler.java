package com.chat.server.handler;

import com.chat.dao.MembershipDao;
import com.chat.dao.MessageDao;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.*;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import com.google.gson.JsonObject;

@MessageHandler(type = MessageType.GROUP_CHANGE_REQ)
public final class GroupChangeHandler implements MessageProcessor {
    @Override public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject req = Json.parseObject(frame.getContentAsString());
        String action = Json.readString(req, "action", "");
        MembershipDao changes = new MembershipDao();
        JsonObject result = new JsonObject();
        if ("status".equals(action)) {
            String revision = changes.receipt(me, Json.readString(req, "requestKey", null));
            result.addProperty("found", revision != null);
            if (revision != null) result.addProperty("revision", revision);
            Reply.success(c, MessageType.GROUP_CHANGE_RESP, me, result);
            return;
        }
        String group = MessageDao.peer(Json.readString(req, "groupId", null), true);
        String target = Json.readString(req, "qqId", null);
        String revision = Json.readString(req, "revision", "");
        if (!revision.matches("0|[1-9][0-9]{0,18}") ||
                (revision.length() == 19 && revision.compareTo(Long.toString(Long.MAX_VALUE)) > 0))
            throw new ValidationException(ErrorCode.INVALID_REQUEST, "请先刷新群成员列表");
        synchronized (GroupDelivery.lock(group)) {
            MembershipDao.Change change = changes.change(me, group, action, target, Long.parseLong(revision),
                    frame.getClientMsgId());
            result.addProperty("groupId", group);
            result.addProperty("revision", Long.toString(change.revision));
            result.addProperty("replayed", change.replayed);
            Reply.success(c, MessageType.GROUP_CHANGE_RESP, me, result);
            for (String user : change.notify) {
                if (user.equals(me)) continue;
                JsonObject note = new JsonObject();
                note.addProperty("groupId", group);
                note.addProperty("revision", Long.toString(change.revision));
                note.addProperty("membershipChanged", user.equalsIgnoreCase(target));
                sessions.sendToUser(user, ChatMessage.builder().type(MessageType.GROUP_CHANGED)
                        .senderId(Reply.SYSTEM_SENDER).receiverId(user).content(note.toString()).build());
            }
        }
    }
}

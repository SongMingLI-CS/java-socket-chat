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

@MessageHandler(type = MessageType.CONVERSATION_LIST_REQ)
public final class ConversationListHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonArray visible = new JsonArray();
        JsonArray hidden = new JsonArray();
        long count = 0;
        for (Conversation v : new MessageDao().findConversations(me)) {
            JsonObject o = new JsonObject();
            o.addProperty("peerId", v.getPeerId());
            o.addProperty("group", v.isGroup());
            if (v.isGroup()) o.addProperty("membershipId", Long.toString(v.getMembershipId()));
            o.addProperty("pinned", v.isPinned());
            o.addProperty("muted", v.isMuted());
            o.addProperty("peerName", v.getPeerName());
            if (v.isHidden()) {
                hidden.add(o);
                continue;
            }
            o.addProperty("avatarUrl", v.getAvatarUrl());
            o.addProperty("lastMsgId", v.getLastMsgId());
            String preview = v.getLastContent();
            if (preview.codePointCount(0, preview.length()) > 120)
                preview = preview.substring(0, preview.offsetByCodePoints(0, 120)) + "…";
            o.addProperty("lastContent", preview);
            o.addProperty("lastFromMe", v.isLastFromMe());
            o.addProperty("lastAuthor", v.getLastAuthor());
            o.addProperty("unread", v.getUnreadCount());
            o.addProperty("firstUnreadId", v.getFirstUnreadId());
            o.addProperty("online", !v.isGroup() && sessions.isOnline(v.getPeerId()));
            o.addProperty("timestamp", ChatHistoryHandler.toEpochMillis(v.getLastTime()));
            visible.add(o);
            if (!v.isMuted()) count += v.getUnreadCount();
        }
        JsonObject result = new JsonObject();
        result.add("conversations", visible);
        result.add("hidden", hidden);
        result.addProperty("unreadTotal", count);
        result.addProperty("friendCount", new FriendDao().findFriendIds(me).size());
        Reply.success(c, MessageType.CONVERSATION_LIST_RESP, me, result);
    }
}

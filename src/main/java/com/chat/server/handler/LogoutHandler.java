package com.chat.server.handler;

import com.chat.dao.UserTokenDao;
import com.chat.db.Store;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.*;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonObject;

@MessageHandler(type = MessageType.LOGOUT_REQ)
public final class LogoutHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage message, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String id = c.getCurrentUserId();
        synchronized (sessions.lock(id)) {
            if (!sessions.detach(c)) {
                Reply.error(c, ErrorCode.UNAUTHENTICATED, "会话已结束");
                return;
            }
            JsonObject payload = new JsonObject();
            try {
                int removed = new UserTokenDao().deleteByUser(id);
                payload.addProperty("revocation", "complete");
                payload.addProperty("revokedTokens", removed);
                Reply.success(c, MessageType.LOGOUT_RESP, id, payload);
            } catch (Store.Unavailable failure) {
                payload.addProperty("success", false);
                payload.addProperty("revocation", "unknown");
                payload.addProperty("message", "本机已退出，其他登录的撤销结果未确认");
                Reply.send(c, MessageType.LOGOUT_RESP, id, payload);
            } finally {
                c.getSession().finish();
            }
        }
        PresenceNotifier.notifyFriendsOffline(id);
    }
}

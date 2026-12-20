package com.chat.server.handler;

import com.chat.config.ProjectConfig;
import com.chat.dao.UserDao;
import com.chat.dao.UserTokenDao;
import com.chat.db.Store;
import com.chat.entity.User;
import com.chat.entity.UserToken;
import com.chat.protocol.*;
import com.chat.server.*;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.*;
import com.google.gson.JsonObject;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;

@MessageHandler(type = MessageType.LOGIN_REQ)
public final class LoginHandler implements MessageProcessor {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final UserDao users = new UserDao();
    private final UserTokenDao tokens = new UserTokenDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        if (c.isLoggedIn() || c.isClosed()) {
            fail(c, ErrorCode.CONFLICT, "切换账号前请先退出并重新连接");
            return;
        }
        JsonObject req = Json.parseObject(message.getContentAsString());
        String old = Json.readString(req, "token", null);
        String name = old == null ? Json.readString(req, "username", null) : null;
        if (!AuthBudget.enter(c, name != null && name.length() <= 20 ? name : null, false)) {
            fail(c, ErrorCode.RATE_LIMITED, "登录操作太频繁，请稍后再试");
            return;
        }
        try {
            User user;
            if (old != null) {
                UserToken found = old.length() <= 100 ? tokens.findByToken(old) : null;
                if (found == null || found.isExpired()) {
                    fail(c, ErrorCode.UNAUTHENTICATED, "登录状态已失效，请重新登录");
                    return;
                }
                user = users.findByQqId(found.getQqId());
            } else {
                String raw = Validator.loginPassword(Json.readString(req, "password", null));
                user = users.findByQqId(Validator.requireQqId(name));
                if (user == null || !PasswordUtil.verify(raw, user.getPassword())) {
                    fail(c, ErrorCode.UNAUTHENTICATED, "账号或密码不正确");
                    return;
                }
                if (PasswordUtil.legacy(user.getPassword())) {
                    String upgraded = PasswordUtil.hash(raw);
                    if (!users.upgradePassword(user.getQqId(), user.getPassword(), upgraded)) {
                        fail(c, ErrorCode.CONFLICT, "登录信息已更新，请重新登录");
                        return;
                    }
                }
            }
            if (user == null) { fail(c, ErrorCode.UNAUTHENTICATED, "请重新登录"); return; }
            String id = user.getQqId();
            boolean remember = old != null || Json.readBoolean(req, "rememberRequested", true);
            synchronized (sessions.lock(id)) {
                if (c.isClosed() || c.isLoggedIn()) return;
                UserToken next = remember ? issue(id) : null;
                if (old != null && !tokens.rotate(old, next)) {
                    fail(c, ErrorCode.UNAUTHENTICATED, "登录状态已过期，请重新登录");
                    return;
                }
                if (old == null && next != null) {
                    try { if (!tokens.save(next)) next = null; }
                    catch (Store.Unavailable failure) { next = null; }
                }
                if (!sessions.attach(c, id, user.getNickname())) {
                    if (next != null) tokens.deleteByToken(next.getToken());
                    return;
                }
                AuthBudget.success(id);
                JsonObject result = new JsonObject();
                result.addProperty("qqId", id);
                result.addProperty("nickname", user.getNickname());
                result.addProperty("signature", user.getSignature());
                result.addProperty("avatarUrl", user.getAvatarUrl());
                result.addProperty("sessionState", "authenticated");
                result.addProperty("rememberRequested", remember);
                result.addProperty("resumeAvailable", next != null);
                if (next != null) {
                    result.addProperty("token", next.getToken());
                    result.addProperty("expiresAt", ChatHistoryHandler.toEpochMillis(next.getExpireAt()));
                }
                result.addProperty("heartbeatIntervalSeconds", ProjectConfig.heartbeatIntervalSeconds());
                result.addProperty("serverTime", System.currentTimeMillis());
                Reply.success(c, MessageType.LOGIN_RESP, id, result);
            }
            if (sessions.current(c)) PresenceNotifier.notifyFriendsOnline(id, user.getNickname());
        } catch (ValidationException e) {
            fail(c, e.getErrorCode(), e.getMessage());
        } catch (Store.Unavailable e) {
            fail(c, ErrorCode.SERVICE_UNAVAILABLE, "登录服务暂不可用，请稍后重试");
        } finally {
            AuthBudget.leave();
        }
    }

    private static UserToken issue(String id) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return new UserToken(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), id,
                LocalDateTime.now().plusHours(ProjectConfig.tokenTtlHours()));
    }

    private static void fail(ChannelContext c, ErrorCode code, String text) {
        Reply.failure(c, MessageType.LOGIN_RESP, null, code, text);
    }
}

package com.chat.server;

import com.chat.dao.FriendDao;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.logging.Logger;

/**
 * 在线状态广播助手（PresenceNotifier）。
 *
 * <p>用户登录/断开时，向其<b>在线好友</b>推送 {@code STATUS_NOTIFY}，
 * 使好友端的好友列表能实时点亮/熄灭在线状态圆点。下线场景仅在用户
 * 确实已不在线（所有连接都已注销）时才广播，避免“多端登录顶掉一端”
 * 时误报下线。</p>
 *
 * @author java-socket-chat
 * @since 1.2.0
 */
public final class PresenceNotifier {

    private static final Logger LOGGER = Logger.getLogger(PresenceNotifier.class.getName());

    private PresenceNotifier() {
    }

    /**
     * 广播用户上线。
     *
     * @param qqId     用户 QQ 号
     * @param nickname 用户昵称
     */
    public static void notifyFriendsOnline(String qqId, String nickname) {
        broadcast(qqId, true, nickname, null);
    }

    public static void notifyProfileChanged(com.chat.entity.User user) {
        broadcast(user.getQqId(), true, user.getNickname(), user);
    }

    /**
     * 广播用户下线（仅当该用户已无任何在线连接时）。
     *
     * @param qqId 用户 QQ 号
     */
    public static void notifyFriendsOffline(String qqId) {
        if (qqId == null) {
            return;
        }
        SessionManager sessionManager = SessionManager.getInstance();
        if (sessionManager.isOnline(qqId)) {
            // 该账号仍有其他在线连接（多端登录），不广播下线
            return;
        }
        broadcast(qqId, false, null, null);
    }

    /**
     * 向该用户的在线好友推送状态通知。
     */
    private static void broadcast(String qqId, boolean online, String nickname, com.chat.entity.User profile) {
        if (qqId == null) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("qqId", qqId);
        payload.addProperty("online", online);
        if (nickname != null) {
            payload.addProperty("nickname", nickname);
        }
        if (profile != null) {
            payload.addProperty("avatarUrl", profile.getAvatarUrl());
            payload.addProperty("signature", profile.getSignature());
        }
        String content = payload.toString();
        SessionManager sessionManager = SessionManager.getInstance();
        List<String> friendIds;
        try {
            friendIds = new FriendDao().findFriendIds(qqId);
        } catch (Exception e) {
            LOGGER.warning("查询好友列表失败，跳过状态广播");
            return;
        }
        for (String friendId : friendIds) {
            if (sessionManager.isOnline(qqId) != online) return;
            if (sessionManager.isOnline(friendId)) {
                ChatMessage notify = ChatMessage.builder()
                        .type(MessageType.STATUS_NOTIFY)
                        .senderId("0")
                        .receiverId(friendId)
                        .content(content)
                        .build();
                sessionManager.sendToUser(friendId, notify);
            }
        }
    }
}

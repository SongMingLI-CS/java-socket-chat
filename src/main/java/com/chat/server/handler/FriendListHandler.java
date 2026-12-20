package com.chat.server.handler;

import com.chat.dao.FriendDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * 好友列表处理器（FriendListHandler）。
 *
 * <p>处理 {@code FRIEND_LIST_REQ}：返回当前登录用户的好友列表，
 * 每个好友附带<b>实时在线状态</b>（由 {@link SessionManager} 判定）
 * 与未读消息数，并额外给出「待处理好友申请数」供前端渲染角标。</p>
 *
 * <p>数据来源为 {@code friends} 联表 {@code users}（{@link FriendDao#findFriendProfiles}），
 * 未读数来自冷热消息和群阅读进度聚合，待处理申请数来自 {@code friend_requests}——
 * 三项统计来自同一可重复读快照，在线状态从当前会话取值。</p>
 *
 * @author java-socket-chat
 * @since 1.2.0
 */
@MessageHandler(type = MessageType.FRIEND_LIST_REQ)
public class FriendListHandler implements MessageProcessor {

    private final FriendDao friendDao = new FriendDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.FRIEND_LIST_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        FriendDao.Snapshot snapshot = friendDao.snapshot(me);
        List<User> friends = snapshot.profiles;
        java.util.Map<String, Integer> unread = snapshot.unread;
        JsonArray array = new JsonArray();
        for (User friend : friends) {
            JsonObject item = new JsonObject();
            item.addProperty("qqId", friend.getQqId());
            item.addProperty("nickname", friend.getNickname());
            item.addProperty("signature", friend.getSignature());
            item.addProperty("avatarUrl", friend.getAvatarUrl());
            item.addProperty("online", sessionManager.isOnline(friend.getQqId()));
            item.addProperty("unread", unread.getOrDefault(friend.getQqId(), 0));
            array.add(item);
        }

        JsonObject payload = new JsonObject();
        payload.add("friends", array);
        payload.addProperty("friendsOnly", com.chat.config.ProjectConfig.friendsOnly());
        payload.addProperty("pendingRequestCount", snapshot.pending);
        payload.addProperty("unreadTotal", snapshot.unreadTotal);
        payload.addProperty("friendsUnreadTotal", friends.stream()
                .mapToLong(f -> unread.getOrDefault(f.getQqId(), 0)).sum());
        Reply.success(context, MessageType.FRIEND_LIST_RESP, me, payload);
    }
}

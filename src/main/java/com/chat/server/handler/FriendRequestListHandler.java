package com.chat.server.handler;

import com.chat.dao.FriendRequestDao;
import com.chat.entity.FriendRequest;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * 好友申请列表处理器（FriendRequestListHandler）。
 *
 * <p>处理 {@code FRIEND_REQ_LIST}：返回「我收到的」与「我发出的」两组申请，
 * 并附上待处理数量，供前端绘制角标。数据全部来自 {@code friend_requests}
 * 表，不做任何本地缓存，因此多端登录时状态天然一致。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.FRIEND_REQ_LIST)
public class FriendRequestListHandler implements MessageProcessor {

    /** 单次返回的申请条数上限。 */
    private static final int PAGE_SIZE = 100;

    private final FriendRequestDao friendRequestDao = new FriendRequestDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.FRIEND_REQ_LIST_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject payload = new JsonObject();
        payload.add("received", toArray(friendRequestDao.findReceived(me, false, PAGE_SIZE), true));
        payload.add("sent", toArray(friendRequestDao.findSent(me, PAGE_SIZE), false));
        payload.addProperty("pendingCount", friendRequestDao.countPending(me));
        Reply.success(context, MessageType.FRIEND_REQ_LIST_RESP, me, payload);
    }

    /**
     * 申请列表 → JSON 数组。
     *
     * @param requests     申请列表
     * @param inbound      是否为「我收到的」（决定取哪个昵称字段）
     * @return JSON 数组
     */
    private JsonArray toArray(java.util.List<FriendRequest> requests, boolean inbound) {
        JsonArray array = new JsonArray();
        for (FriendRequest request : requests) {
            JsonObject item = new JsonObject();
            item.addProperty("id", request.getId());
            item.addProperty("note", request.getNote());
            item.addProperty("fromId", request.getFromId());
            item.addProperty("toId", request.getToId());
            item.addProperty("status", request.getStatus());
            item.addProperty("statusText", request.statusText());
            item.addProperty("inbound", inbound);
            item.addProperty("peerId", inbound ? request.getFromId() : request.getToId());
            item.addProperty("peerNickname", inbound ? request.getFromNickname() : request.getToNickname());
            if (request.getCreatedAt() != null) {
                item.addProperty("createdAt", request.getCreatedAt().toString());
            }
            if (request.getUpdatedAt() != null) {
                item.addProperty("updatedAt", request.getUpdatedAt().toString());
            }
            array.add(item);
        }
        return array;
    }
}

package com.chat.server.handler;

import com.chat.dao.FriendDao;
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
import com.google.gson.JsonObject;

import java.util.logging.Logger;

/**
 * 好友申请处理处理器（FriendRequestHandleHandler）。
 *
 * <p>处理 {@code FRIEND_REQ_HANDLE}：接收方同意或拒绝一条申请。这是好友关系
 * <b>唯一的建立入口</b>——只有申请的目标用户本人调用本处理器并选择「同意」，
 * 才会写入 {@code friends} 表的双向记录。</p>
 *
 * <h2>权限校验</h2>
 * <ul>
 *     <li>身份取自服务端连接上下文，不信任报文；</li>
 *     <li>{@code FriendRequestDao.updateStatus} 的 SQL 中硬编码了
 *         {@code AND to_id = ?}，因此即使有人伪造别人的 {@code requestId}，
 *         更新语句也匹配不到任何行——权限由数据层兜底，而非仅靠上层判断。</li>
 * </ul>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.FRIEND_REQ_HANDLE)
public class FriendRequestHandleHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(FriendRequestHandleHandler.class.getName());

    private final FriendRequestDao friendRequestDao = new FriendRequestDao();

    private final FriendDao friendDao = new FriendDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.FRIEND_REQ_HANDLE_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        Long requestId = Json.readLong(request, "requestId", null);
        boolean accept = Json.readBoolean(request, "accept", false);
        if (requestId == null) {
            Reply.failure(context, MessageType.FRIEND_REQ_HANDLE_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "缺少申请 ID");
            return;
        }

        FriendRequest entity = friendRequestDao.findById(requestId);
        if (entity == null) {
            Reply.failure(context, MessageType.FRIEND_REQ_HANDLE_RESP, me, ErrorCode.NOT_FOUND, "申请不存在");
            return;
        }
        // 显式权限判断：只有接收方可以处理（数据层 updateStatus 会再次兜底）
        if (!me.equals(entity.getToId())) {
            Reply.failure(context, MessageType.FRIEND_REQ_HANDLE_RESP, me,
                    ErrorCode.FORBIDDEN, "只能处理发给自己的申请");
            return;
        }
        if (entity.getStatus() != FriendRequest.STATUS_PENDING) {
            Reply.failure(context, MessageType.FRIEND_REQ_HANDLE_RESP, me,
                    ErrorCode.CONFLICT, "该申请已处理（" + entity.statusText() + "）");
            return;
        }

        int targetStatus = accept ? FriendRequest.STATUS_ACCEPTED : FriendRequest.STATUS_REJECTED;
        boolean updated = friendRequestDao.updateStatus(requestId, me, targetStatus);
        if (!updated) {
            // 并发场景：另一台设备刚刚处理过
            Reply.failure(context, MessageType.FRIEND_REQ_HANDLE_RESP, me,
                    ErrorCode.CONFLICT, "申请已被处理，请刷新后查看");
            return;
        }

        boolean friendshipCreated = false;
        if (accept) {
            friendshipCreated = friendDao.addFriendship(me, entity.getFromId());
            // 即便已存在好友关系（例如另一方向已添加），也视为成功
            if (!friendshipCreated) {
                friendshipCreated = friendDao.isFriend(me, entity.getFromId());
            }
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("requestId", requestId);
        payload.addProperty("accepted", accept);
        payload.addProperty("peerId", entity.getFromId());
        payload.addProperty("friendshipCreated", friendshipCreated);
        Reply.success(context, MessageType.FRIEND_REQ_HANDLE_RESP, me, payload);
        LOGGER.info("好友申请处理: id=" + requestId + " by " + me + " accept=" + accept);

        if (accept) {
            // 双方都刷新好友列表
            notifyRefresh(sessionManager, me);
            notifyRefresh(sessionManager, entity.getFromId());
        }
    }

    /**
     * 向在线用户推送「好友关系已变化」通知。
     *
     * @param sessionManager 会话管理器
     * @param qqId           目标用户
     */
    private void notifyRefresh(SessionManager sessionManager, String qqId) {
        if (qqId == null || !sessionManager.isOnline(qqId)) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("action", "refresh");
        payload.addProperty("qqId", qqId);
        com.chat.protocol.ChatMessage notify = com.chat.protocol.ChatMessage.builder()
                .type(MessageType.FRIEND_UPDATE)
                .senderId(Reply.SYSTEM_SENDER)
                .receiverId(qqId)
                .content(payload.toString())
                .build();
        sessionManager.sendToUser(qqId, notify);
    }
}

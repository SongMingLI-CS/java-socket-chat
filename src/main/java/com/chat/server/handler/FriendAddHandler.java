package com.chat.server.handler;

import com.chat.dao.FriendDao;
import com.chat.dao.FriendRequestDao;
import com.chat.dao.UserDao;
import com.chat.entity.FriendRequest;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import com.google.gson.JsonObject;

import java.util.logging.Logger;

/**
 * 添加好友请求处理器（FriendAddHandler）。
 *
 * <h2>安全修复说明</h2>
 * <p>改造前本处理器直接调用 {@code FriendDao.addFriendship(me, target)} 建立<b>双向</b>
 * 好友关系——也就是说，只要知道对方 QQ 号，任何人都能把陌生人单方面塞进自己的
 * 好友列表并出现在对方的会话列表里，既无确认环节也无权限边界。</p>
 *
 * <p>改造后本处理器只<b>创建一条待处理的好友申请</b>（写入 {@code friend_requests}
 * 表，状态 0），真正的双向关系只能在对方调用
 * {@link FriendRequestHandleHandler} 并选择「同意」时才建立。这样：
 * 越权写入被彻底阻断，且申请记录可审计。</p>
 *
 * <p>协议类型沿用 {@link MessageType#FRIEND_ADD_REQ}（语义由「直接添加」收窄为
 * 「发起申请」），因此老客户端无需改动报文结构即可获得安全行为。</p>
 *
 * @author java-socket-chat
 * @since 1.2.0
 */
@MessageHandler(type = MessageType.FRIEND_ADD_REQ)
public class FriendAddHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(FriendAddHandler.class.getName());

    private final FriendDao friendDao = new FriendDao();

    private final FriendRequestDao friendRequestDao = new FriendRequestDao();

    private final UserDao userDao = new UserDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String targetId;
        try {
            targetId = Validator.requireQqId(Json.readString(request, "qqId", null));
        } catch (ValidationException e) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, null, e.getErrorCode(), e.getMessage());
            return;
        }

        if (me.equals(targetId)) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, targetId,
                    ErrorCode.VALIDATION_FAILED, "不能添加自己为好友");
            return;
        }
        User target = userDao.findByQqId(targetId);
        if (target == null) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, targetId, ErrorCode.NOT_FOUND, "对方账号不存在");
            return;
        }
        if (friendDao.isFriend(me, targetId)) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, targetId,
                    ErrorCode.CONFLICT, "你们已经是好友了");
            return;
        }
        if (friendRequestDao.hasPending(me, targetId)) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, targetId,
                    ErrorCode.CONFLICT, "已发送过申请，请等待对方处理");
            return;
        }

        FriendRequest entity = new FriendRequest();
        entity.setFromId(me);
        entity.setToId(targetId);
        long requestId = friendRequestDao.create(entity);
        if (requestId <= 0) {
            Reply.failure(context, MessageType.FRIEND_ADD_RESP, targetId,
                    ErrorCode.SERVICE_UNAVAILABLE, "申请提交失败，请稍后重试");
            return;
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("qqId", targetId);
        payload.addProperty("requestId", requestId);
        payload.addProperty("message", "好友申请已发送，等待对方同意");
        Reply.success(context, MessageType.FRIEND_ADD_RESP, targetId, payload);

        // 对方在线则实时提醒，促其打开好友申请列表
        notifyTarget(sessionManager, targetId, requestId,
                Json.readString(request, "message", null), me, context.getNickname());

        LOGGER.info("好友申请已创建: " + me + " -> " + targetId + " (id=" + requestId + ")");
    }

    /**
     * 向被申请方推送实时提醒。
     *
     * @param sessionManager 会话管理器
     * @param targetId       被申请方
     * @param requestId      申请 ID
     * @param note           申请附言（可为 {@code null}）
     * @param fromId         申请人
     * @param fromNickname   申请人昵称
     */
    private void notifyTarget(SessionManager sessionManager, String targetId, long requestId,
                              String note, String fromId, String fromNickname) {
        if (!sessionManager.isOnline(targetId)) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("requestId", requestId);
        payload.addProperty("fromId", fromId);
        payload.addProperty("fromNickname", fromNickname);
        payload.addProperty("note", note);
        ChatMessage notify = ChatMessage.builder()
                .type(MessageType.FRIEND_REQ_NOTIFY)
                .senderId(Reply.SYSTEM_SENDER)
                .receiverId(targetId)
                .content(payload.toString())
                .build();
        sessionManager.sendToUser(targetId, notify);
    }
}

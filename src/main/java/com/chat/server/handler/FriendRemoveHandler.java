package com.chat.server.handler;

import com.chat.dao.FriendDao;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 删除好友请求处理器（FriendRemoveHandler）。
 *
 * <p>处理 {@code FRIEND_REMOVE_REQ}：解除与对方的<b>双向</b>好友关系并返回
 * {@code FRIEND_REMOVE_RESP}；若对方在线，推送 {@code FRIEND_UPDATE} 促其刷新列表。</p>
 *
 * @author java-socket-chat
 * @since 1.2.0
 */
@MessageHandler(type = MessageType.FRIEND_REMOVE_REQ)
public class FriendRemoveHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(FriendRemoveHandler.class.getName());

    private static final Gson GSON = new Gson();

    private final FriendDao friendDao = new FriendDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            sendResponse(context, false, null, "请先登录");
            return;
        }

        RemoveRequest request = parseRequest(message);
        if (request == null || request.getQqId() == null || request.getQqId().trim().isEmpty()) {
            sendResponse(context, false, null, "请求格式错误");
            return;
        }
        String targetId = request.getQqId().trim();
        if (!friendDao.isFriend(me, targetId)) {
            sendResponse(context, false, targetId, "你们不是好友");
            return;
        }
        if (!friendDao.removeFriendship(me, targetId)) {
            sendResponse(context, false, targetId, "删除失败，请稍后重试");
            return;
        }

        sendResponse(context, true, targetId, null);
        if (sessionManager.isOnline(targetId)) {
            UpdatePayload payload = new UpdatePayload("removed", me, null);
            ChatMessage notify = ChatMessage.builder()
                    .type(MessageType.FRIEND_UPDATE)
                    .senderId("0")
                    .receiverId(targetId)
                    .content(GSON.toJson(payload))
                    .build();
            sessionManager.sendToUser(targetId, notify);
        }
    }

    private void sendResponse(ChannelContext context, boolean success,
                              String qqId, String errorMessage) {
        RemoveResponse response = new RemoveResponse(success, qqId, errorMessage);
        ChatMessage resp = ChatMessage.builder()
                .type(MessageType.FRIEND_REMOVE_RESP)
                .senderId("0")
                .receiverId(context.getCurrentUserId())
                .content(GSON.toJson(response))
                .build();
        try {
            context.send(resp);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "发送删除好友响应失败", e);
        }
    }

    private RemoveRequest parseRequest(ChatMessage message) {
        try {
            String content = message.getContentAsString();
            if (content == null || content.trim().isEmpty()) {
                return null;
            }
            return GSON.fromJson(content, RemoveRequest.class);
        } catch (JsonSyntaxException e) {
            LOGGER.log(Level.WARNING, "删除好友请求 JSON 解析失败", e);
            return null;
        }
    }

    /** 删除好友请求载荷。 */
    public static class RemoveRequest {
        private String qqId;

        public String getQqId() {
            return qqId;
        }

        public void setQqId(String qqId) {
            this.qqId = qqId;
        }
    }

    /** 删除好友响应载荷。 */
    public static class RemoveResponse {
        private boolean success;
        private String qqId;
        private String message;

        public RemoveResponse() {
        }

        public RemoveResponse(boolean success, String qqId, String message) {
            this.success = success;
            this.qqId = qqId;
            this.message = message;
        }

        public boolean isSuccess() {
            return success;
        }

        public String getQqId() {
            return qqId;
        }

        public String getMessage() {
            return message;
        }
    }

    /** 好友变更通知载荷。 */
    public static class UpdatePayload {
        private String action;
        private String qqId;
        private String nickname;

        public UpdatePayload() {
        }

        public UpdatePayload(String action, String qqId, String nickname) {
            this.action = action;
            this.qqId = qqId;
            this.nickname = nickname;
        }

        public String getAction() {
            return action;
        }

        public String getQqId() {
            return qqId;
        }

        public String getNickname() {
            return nickname;
        }
    }
}

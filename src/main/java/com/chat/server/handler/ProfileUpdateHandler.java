package com.chat.server.handler;

import com.chat.dao.UserDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.PresenceNotifier;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import com.google.gson.JsonObject;

import java.util.logging.Logger;

/**
 * 资料更新处理器（ProfileUpdateHandler）。
 *
 * <p>处理 {@code PROFILE_UPDATE_REQ}，允许修改昵称、个性签名与头像地址：</p>
 * <pre>{@code
 * { "nickname": "新昵称", "signature": "新签名", "avatarUrl": "https://..." }
 * }</pre>
 *
 * <h2>安全约束</h2>
 * <ul>
 *     <li>只能改<b>自己</b>的资料——身份取自连接上下文，载荷里没有 userId 字段可伪造；</li>
 *     <li>不能通过本接口修改口令或账号，避免「改资料」越权为「改密码」；</li>
 *     <li>长度与格式受限，与数据库列宽对齐，防止插入失败或超长内容污染列表渲染。</li>
 * </ul>
 *
 * <p>更新成功后会把新昵称写回连接上下文，并通知在线好友刷新（好友列表里显示的
 * 昵称需要保持一致）。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.PROFILE_UPDATE_REQ)
public class ProfileUpdateHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(ProfileUpdateHandler.class.getName());

    private final UserDao userDao = new UserDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.PROFILE_UPDATE_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        if (request == null) {
            Reply.failure(context, MessageType.PROFILE_UPDATE_RESP, me, ErrorCode.INVALID_REQUEST, null);
            return;
        }

        String nickname = Json.readString(request, "nickname", null);
        String signature = Json.readString(request, "signature", null);
        String avatarUrl = Json.readString(request, "avatarUrl", null);
        try {
            if (nickname != null) {
                nickname = Validator.requireText(nickname, "昵称");
                Validator.requireMaxLength(nickname, Validator.MAX_NICKNAME_LENGTH, "昵称");
            }
            if (signature != null) {
                Validator.requireMaxLength(signature, Validator.MAX_SIGNATURE_LENGTH, "个性签名");
            }
            if (avatarUrl != null) {
                Validator.requireMaxLength(avatarUrl, Validator.MAX_AVATAR_LENGTH, "头像地址");
            }
        } catch (ValidationException e) {
            Reply.failure(context, MessageType.PROFILE_UPDATE_RESP, me, e.getErrorCode(), e.getMessage());
            return;
        }

        if (nickname == null && signature == null && avatarUrl == null) {
            Reply.failure(context, MessageType.PROFILE_UPDATE_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "没有需要更新的字段");
            return;
        }

        boolean updated = userDao.updateProfile(me, nickname, signature, avatarUrl);
        if (!updated) {
            Reply.failure(context, MessageType.PROFILE_UPDATE_RESP, me,
                    ErrorCode.SERVICE_UNAVAILABLE, "资料更新失败，请稍后重试");
            return;
        }

        // 昵称变化需要同步到连接上下文（好友申请通知等处会用到）
        User latest = userDao.findByQqId(me);
        JsonObject payload = new JsonObject();
        if (latest != null) {
            context.setNickname(latest.getNickname());
            payload.addProperty("qqId", latest.getQqId());
            payload.addProperty("nickname", latest.getNickname());
            payload.addProperty("signature", latest.getSignature());
            payload.addProperty("avatarUrl", latest.getAvatarUrl());
        }
        Reply.success(context, MessageType.PROFILE_UPDATE_RESP, me, payload);
        LOGGER.info("资料已更新: " + me);

        // 昵称变了，让在线好友刷新列表以保持一致
        if (nickname != null) {
            PresenceNotifier.notifyFriendsOnline(me, nickname);
        }
    }
}

package com.chat.server.handler;

import com.chat.dao.ChatGroupDao;
import com.chat.dao.UserDao;
import com.chat.entity.ChatGroup;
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
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * 创建群处理器（GroupCreateHandler）。
 *
 * <p>处理 {@code GROUP_CREATE_REQ}：</p>
 * <pre>{@code
 * { "name": "项目组", "members": ["10002", "10003"] }
 * }</pre>
 *
 * <p>改造前协议里虽有 {@code GROUP_CHAT} 枚举，却既没有建群入口也没有落库，
 * 属于「只有枚举没有能力」。本处理器与 {@link GroupListHandler}、
 * {@link GroupChatHandler} 一起补齐群聊链路。</p>
 *
 * <p>成员校验：邀请的 QQ 号必须真实存在，去重后由
 * {@link ChatGroupDao#create} 在同一事务内写入群与成员（失败整体回滚），
 * 避免出现「群建好了但成员没进去」的半成品数据。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.GROUP_CREATE_REQ)
public class GroupCreateHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(GroupCreateHandler.class.getName());

    /** 单次建群可邀请的成员上限。 */
    private static final int MAX_INVITE = 50;

    private final ChatGroupDao chatGroupDao = new ChatGroupDao();

    private final UserDao userDao = new UserDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.GROUP_CREATE_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String name;
        List<String> members = new ArrayList<>();
        try {
            name = Validator.requireText(Json.readString(request, "name", null), "群名称");
            Validator.requireMaxLength(name, Validator.MAX_GROUP_NAME_LENGTH, "群名称");
            JsonElement membersElement = request == null ? null : request.get("members");
            if (membersElement != null && membersElement.isJsonArray()) {
                JsonArray array = membersElement.getAsJsonArray();
                for (JsonElement element : array) {
                    if (members.size() >= MAX_INVITE) {
                        break;
                    }
                    String candidate = element.getAsString();
                    if (candidate != null && !candidate.trim().isEmpty() && !members.contains(candidate.trim())) {
                        members.add(candidate.trim());
                    }
                }
            }
        } catch (ValidationException e) {
            Reply.failure(context, MessageType.GROUP_CREATE_RESP, me, e.getErrorCode(), e.getMessage());
            return;
        } catch (UnsupportedOperationException e) {
            Reply.failure(context, MessageType.GROUP_CREATE_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "members 必须是字符串数组");
            return;
        }

        // 过滤不存在的账号，避免外键约束直接失败
        List<String> validMembers = new ArrayList<>();
        for (String member : members) {
            if (!me.equals(member) && userDao.exists(member)) {
                validMembers.add(member);
            }
        }

        long groupId = chatGroupDao.create(name, me, validMembers);
        if (groupId <= 0) {
            Reply.failure(context, MessageType.GROUP_CREATE_RESP, me,
                    ErrorCode.SERVICE_UNAVAILABLE, "建群失败，请稍后重试");
            return;
        }

        ChatGroup group = chatGroupDao.findById(groupId);
        JsonObject payload = new JsonObject();
        payload.addProperty("groupId", groupId);
        payload.addProperty("name", group != null ? group.getName() : name);
        payload.addProperty("memberCount", chatGroupDao.findMemberIds(groupId).size());
        Reply.success(context, MessageType.GROUP_CREATE_RESP, me, payload);
        LOGGER.info("群已创建: " + groupId + " by " + me);

        // 通知被邀请的在群成员刷新群列表
        for (String member : chatGroupDao.findMemberIds(groupId)) {
            if (member.equals(me) || !sessionManager.isOnline(member)) {
                continue;
            }
            JsonObject notifyPayload = new JsonObject();
            notifyPayload.addProperty("action", "group-created");
            notifyPayload.addProperty("groupId", groupId);
            notifyPayload.addProperty("name", name);
            ChatMessage notify = ChatMessage.builder()
                    .type(MessageType.FRIEND_UPDATE)
                    .senderId(Reply.SYSTEM_SENDER)
                    .receiverId(member)
                    .content(notifyPayload.toString())
                    .build();
            sessionManager.sendToUser(member, notify);
        }
    }
}

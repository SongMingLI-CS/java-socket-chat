package com.chat.server.handler;

import com.chat.dao.ChatGroupDao;
import com.chat.dao.MessageDao;
import com.chat.entity.ChatGroup;
import com.chat.entity.Message;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * 群聊消息处理器（GroupChatHandler）。
 *
 * <p>处理 {@code GROUP_CHAT}：{@code receiverId} 为群号字符串。链路为
 * 「权限校验 → 落库 → 扇出给其他在线成员」。</p>
 *
 * <h2>权限校验（关键）</h2>
 * <p>发送前必须确认发送者确实是该群成员（{@link ChatGroupDao#isMember}）。
 * 改造前 {@code GROUP_CHAT} 类型没有处理器，任何客户端都能以任意群号发消息；
 * 若只做「扇出」而不校验成员身份，就等于开放了一个向任意群广播的接口
 * （典型的越权写入 + 骚扰通道）。</p>
 *
 * <h2>持久化</h2>
 * <p>群消息同样写入 {@code messages}（{@code to_id} = 群号，
 * {@code msg_type = GROUP_CHAT}），因此群历史与私聊共用一套游标分页查询，
 * 不需要第二套存储。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.GROUP_CHAT)
public class GroupChatHandler implements MessageProcessor {

    private final ChatGroupDao chatGroupDao = new ChatGroupDao();

    private final MessageDao messageDao = new MessageDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String senderId = context.getCurrentUserId();
        if (senderId == null) {
            Reply.error(context, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        String groupIdText = message.getReceiverId() == null ? null : message.getReceiverId().trim();
        long groupId;
        String content;
        try {
            if (groupIdText == null || groupIdText.isEmpty()) {
                throw new ValidationException(ErrorCode.VALIDATION_FAILED, "缺少群号");
            }
            groupId = Long.parseLong(groupIdText);
            content = Validator.requireMessageContent(message.getContentAsString());
        } catch (NumberFormatException e) {
            Reply.error(context, ErrorCode.VALIDATION_FAILED, "群号格式非法");
            return;
        } catch (ValidationException e) {
            Reply.error(context, e.getErrorCode(), e.getMessage());
            return;
        }

        ChatGroup group = chatGroupDao.findById(groupId);
        if (group == null) {
            Reply.error(context, ErrorCode.NOT_FOUND, "群不存在");
            return;
        }
        // 越权拦截：只有群成员才能发言
        if (!chatGroupDao.isMember(groupId, senderId)) {
            Reply.error(context, ErrorCode.FORBIDDEN, "你还不是该群成员");
            return;
        }

        Message entity = new Message(senderId, groupIdText, content);
        entity.setMsgType(Message.TYPE_GROUP);
        entity.setClientMsgId(Validator.checkClientMsgId(message.getClientMsgId()));
        long msgId = messageDao.save(entity);
        if (msgId <= 0) {
            Reply.error(context, ErrorCode.SERVICE_UNAVAILABLE, "消息发送失败，请稍后重试");
            return;
        }

        // 给发送者回执
        JsonObject ack = new JsonObject();
        ack.addProperty("clientMsgId", entity.getClientMsgId());
        ack.addProperty("msgId", msgId);
        ack.addProperty("groupId", groupId);
        ack.addProperty("timestamp", PrivateChatHandler.toEpochMillis(entity.getSendTime()));
        Reply.send(context, MessageType.MSG_ACK, senderId, ack);

        // 扇出给其他在线成员（发送者自己的界面已由回执处理）
        List<String> members = chatGroupDao.findMemberIds(groupId);
        for (String member : members) {
            if (member.equals(senderId) || !sessionManager.isOnline(member)) {
                continue;
            }
            ChatMessage outbound = ChatMessage.builder()
                    .type(MessageType.GROUP_CHAT)
                    .senderId(senderId)
                    .receiverId(groupIdText)
                    .content(content)
                    .timestamp(PrivateChatHandler.toEpochMillis(entity.getSendTime()))
                    .status(ChatMessage.STATUS_RECEIVED)
                    .msgId(msgId)
                    .clientMsgId(entity.getClientMsgId())
                    .build();
            sessionManager.sendToUser(member, outbound);
        }
    }
}

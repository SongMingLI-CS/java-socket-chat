package com.chat.server.handler;

import com.chat.dao.MessageDao;
import com.chat.dao.UserDao;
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

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 私聊消息处理器（PrivateChatHandler）。
 *
 * <h2>改造前后对比（这是本项目最关键的一处真实化改造）</h2>
 * <table border="1">
 *   <caption>行为对比</caption>
 *   <tr><th>维度</th><th>改造前</th><th>改造后</th></tr>
 *   <tr>
 *     <td>消息落库</td>
 *     <td>接收者在线时<b>只在内存转发一次</b>，刷新页面全部丢失</td>
 *     <td>无论对方在不在线，先写 {@code messages} 表再转发</td>
 *   </tr>
 *   <tr>
 *     <td>发送者身份</td>
 *     <td>直接信任报文里的 {@code senderId}，可被伪造成任何人</td>
 *     <td>一律取服务端连接上下文中的登录身份</td>
 *   </tr>
 *   <tr>
 *     <td>发送回执</td>
 *     <td>无，前端只能假定成功</td>
 *     <td>回 {@code MSG_ACK}，携带数据库主键与客户端消息 ID</td>
 *   </tr>
 *   <tr>
 *     <td>文字校验</td>
 *     <td>无，超长/控制字符可直达数据库</td>
 *     <td>长度与字符校验，失败回结构化错误帧</td>
 *   </tr>
 * </table>
 *
 * <h2>为什么离线消息不再写 {@code offline_messages}？</h2>
 * <p>未读标记本身就在 {@code messages.is_read} 上，若再往另一张表写一份副本，
 * 就会出现「两张表都可能代表待投递消息」的双写一致性问题。现在统一以
 * {@code messages} 为唯一事实来源：登录时按 {@code to_id + is_read = 0}
 * 补推未读，补推后原地标记已读。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
@MessageHandler(type = MessageType.PRIVATE_CHAT)
public class PrivateChatHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(PrivateChatHandler.class.getName());

    private final MessageDao messageDao = new MessageDao();

    private final UserDao userDao = new UserDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            LOGGER.warning("私聊处理：无法获取连接上下文，忽略");
            return;
        }
        // 身份以服务端会话为准，绝不信任报文中的 senderId
        String senderId = context.getCurrentUserId();
        if (senderId == null) {
            Reply.error(context, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        String receiverId = message.getReceiverId() == null ? null : message.getReceiverId().trim();
        String content;
        String clientMsgId;
        try {
            if (receiverId == null || receiverId.isEmpty()) {
                throw new ValidationException(ErrorCode.VALIDATION_FAILED, "缺少接收者");
            }
            content = Validator.requireMessageContent(message.getContentAsString());
            clientMsgId = Validator.checkClientMsgId(message.getClientMsgId());
        } catch (ValidationException e) {
            Reply.error(context, e.getErrorCode(), e.getMessage());
            return;
        }

        if (senderId.equals(receiverId)) {
            Reply.error(context, ErrorCode.VALIDATION_FAILED, "不能给自己发送消息");
            return;
        }
        // 接收者必须真实存在，否则外键约束会直接让落库失败
        if (!userDao.exists(receiverId)) {
            Reply.error(context, ErrorCode.NOT_FOUND, "对方账号不存在");
            return;
        }

        // ---- 第一步：持久化（这是「刷新不丢消息」的根本保证） ----
        Message entity = new Message(senderId, receiverId, content);
        entity.setClientMsgId(clientMsgId);
        entity.setMsgType(Message.TYPE_PRIVATE);
        long msgId = messageDao.save(entity);
        if (msgId <= 0) {
            Reply.error(context, ErrorCode.SERVICE_UNAVAILABLE, "消息发送失败，请稍后重试");
            return;
        }

        // ---- 第二步：给发送者回执（含 clientMsgId 与 msgId，便于前端替换乐观气泡） ----
        JsonObject ack = new JsonObject();
        ack.addProperty("clientMsgId", entity.getClientMsgId());
        ack.addProperty("msgId", msgId);
        ack.addProperty("timestamp", toEpochMillis(entity.getSendTime()));
        ack.addProperty("status", ChatMessage.STATUS_SEND_SUCCESS);
        Reply.send(context, MessageType.MSG_ACK, senderId, ack);

        // ---- 第三步：对方在线则实时转发（离线时无需额外动作，未读记录已落库） ----
        if (sessionManager.isOnline(receiverId)) {
            ChatMessage outbound = ChatMessage.builder()
                    .type(MessageType.PRIVATE_CHAT)
                    .senderId(senderId)
                    .receiverId(receiverId)
                    .content(content)
                    .timestamp(toEpochMillis(entity.getSendTime()))
                    .status(ChatMessage.STATUS_RECEIVED)
                    .msgId(msgId)
                    .clientMsgId(entity.getClientMsgId())
                    .build();
            boolean delivered = sessionManager.sendToUser(receiverId, outbound);
            if (!delivered) {
                LOGGER.log(Level.FINE, "转发失败，消息已落库待上线补推: msgId=" + msgId);
            }
        }
    }

    /**
     * {@link LocalDateTime} → 毫秒时间戳。
     *
     * @param time 本地时间
     * @return 毫秒时间戳
     */
    static long toEpochMillis(LocalDateTime time) {
        return time == null
                ? System.currentTimeMillis()
                : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}

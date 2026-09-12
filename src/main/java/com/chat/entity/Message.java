package com.chat.entity;

import com.chat.protocol.MessageType;

import java.time.LocalDateTime;

/**
 * 聊天记录实体类（Entity）。
 *
 * <p>对应数据库表 {@code messages}，是本项目「数据真正落地」的核心载体。
 * 改造前私聊消息仅在接收者在线时于内存中转发一次，页面刷新即永久丢失；
 * 引入本实体后每条消息都会写入 {@code messages} 表，从而支撑历史记录、
 * 未读计数、已读回执与离线补发。</p>
 *
 * <p>字段与列名映射：{@code msg_id} ↔ {@link #msgId}、
 * {@code from_id} ↔ {@link #fromId}、{@code to_id} ↔ {@link #toId}、
 * {@code client_msg_id} ↔ {@link #clientMsgId}、
 * {@code msg_type} ↔ {@link #msgType}、{@code send_time} ↔ {@link #sendTime}、
 * {@code is_read} ↔ {@link #read}。</p>
 *
 * <p><b>关于 {@code clientMsgId}：</b>客户端在发送时生成一个唯一串随消息上行，
 * 服务端据此建立唯一索引。网络抖动导致的重发不会产生重复记录——
 * 这正是「至少一次投递」语义下保证「恰好入库一次」的常规做法。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class Message {

    /** 消息类型：私聊。 */
    public static final String TYPE_PRIVATE = "PRIVATE_CHAT";

    /** 消息类型：群聊。 */
    public static final String TYPE_GROUP = "GROUP_CHAT";

    /** 消息 ID（主键，自增）。 */
    private Long msgId;

    /** 发送者 QQ 号。 */
    private String fromId;

    /** 接收者 QQ 号；群聊时为群号字符串。 */
    private String toId;

    /** 消息正文。 */
    private String content;

    /** 客户端消息 ID，用于幂等去重。 */
    private String clientMsgId;

    /** 消息类型（{@link MessageType} 枚举名）。 */
    private String msgType = TYPE_PRIVATE;

    /** 发送时间。 */
    private LocalDateTime sendTime;

    /** 是否已读。 */
    private boolean read;

    /** 无参构造器。 */
    public Message() {
    }

    /**
     * 便捷构造器（发送时间取当前时间、未读、私聊）。
     *
     * @param fromId 发送者
     * @param toId   接收者
     * @param content 正文
     */
    public Message(String fromId, String toId, String content) {
        this.fromId = fromId;
        this.toId = toId;
        this.content = content;
        this.sendTime = LocalDateTime.now();
    }

    public Long getMsgId() {
        return msgId;
    }

    public void setMsgId(Long msgId) {
        this.msgId = msgId;
    }

    public String getFromId() {
        return fromId;
    }

    public void setFromId(String fromId) {
        this.fromId = fromId;
    }

    public String getToId() {
        return toId;
    }

    public void setToId(String toId) {
        this.toId = toId;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getClientMsgId() {
        return clientMsgId;
    }

    public void setClientMsgId(String clientMsgId) {
        this.clientMsgId = clientMsgId;
    }

    public String getMsgType() {
        return msgType;
    }

    public void setMsgType(String msgType) {
        this.msgType = msgType;
    }

    public LocalDateTime getSendTime() {
        return sendTime;
    }

    public void setSendTime(LocalDateTime sendTime) {
        this.sendTime = sendTime;
    }

    public boolean isRead() {
        return read;
    }

    public void setRead(boolean read) {
        this.read = read;
    }

    /**
     * 判断是否为群聊消息。
     *
     * @return 群聊返回 {@code true}
     */
    public boolean isGroupMessage() {
        return TYPE_GROUP.equals(msgType);
    }

    @Override
    public String toString() {
        return "Message{"
                + "msgId=" + msgId
                + ", fromId='" + fromId + '\''
                + ", toId='" + toId + '\''
                + ", msgType='" + msgType + '\''
                + ", sendTime=" + sendTime
                + ", read=" + read
                + '}';
    }
}

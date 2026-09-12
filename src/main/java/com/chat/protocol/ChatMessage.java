package com.chat.protocol;

import java.io.Serializable;
import java.util.Objects;

/**
 * 通用消息实体（ChatMessage）。
 *
 * <p>该类是即时通讯系统在网络间传输数据的<b>统一载体（DTO）</b>，无论登录、私聊、
 * 群聊、心跳、状态通知还是离线同步，都使用同一个 {@link ChatMessage} 结构，
 * 仅通过 {@link #type} 字段区分语义。这样设计的优势在于：</p>
 * <ul>
 *     <li>协议解析逻辑统一，接收端只需判断 {@code type} 即可完成路由；</li>
 *     <li>新增消息类型时无需改动传输层，只需扩展 {@link MessageType}；</li>
 *     <li>便于在服务器端做统一的日志、鉴权、限流等横切处理。</li>
 * </ul>
 *
 * <h2>Socket 序列化方式</h2>
 * <p>本类实现了 {@link Serializable}，支持两种主流的 Socket 传输方式：</p>
 *
 * <h3>方式一：Java 原生对象序列化（二进制流）</h3>
 * <p>适用于 {@link java.io.ObjectOutputStream} / {@link java.io.ObjectInputStream}：</p>
 * <pre>{@code
 * // 发送端
 * ObjectOutputStream oos = new ObjectOutputStream(socket.getOutputStream());
 * oos.writeObject(chatMessage);   // ChatMessage 整体被序列化为字节流
 * oos.flush();                    // 每次写入后必须 flush，确保数据及时送出
 *
 * // 接收端
 * ObjectInputStream ois = new ObjectInputStream(socket.getInputStream());
 * ChatMessage message = (ChatMessage) ois.readObject();  // 反序列化还原对象
 * }</pre>
 * <p><b>注意事项：</b></p>
 * <ul>
 *     <li>两端必须使用<b>完全一致</b>的类定义与 {@code serialVersionUID}，
 *         否则会抛出 {@link java.io.InvalidClassException}；</li>
 *     <li>{@code content} 字段为 {@link Object} 类型，若放置自定义对象，
 *         该自定义对象也必须实现 {@link Serializable}；</li>
 *     <li>{@code ObjectOutputStream} / {@code ObjectInputStream} 的构造开销较大且会写入流头，
 *         应每连接<b>只创建一次</b>并复用。</li>
 * </ul>
 *
 * <h3>方式二：JSON 文本协议（配合 BufferedReader / PrintWriter）</h3>
 * <p>本类字段均为简单类型，可借助 Gson / Jackson / Fastjson 转为 JSON 字符串后，
 * 通过字符流以“一行一条消息”的方式传输：</p>
 * <pre>{@code
 * // 发送端：对象 -> JSON -> 写出（以换行符作为消息边界）
 * String json = gson.toJson(chatMessage);
 * printWriter.println(json);      // println 自带换行，作为消息分隔符
 * printWriter.flush();
 *
 * // 接收端：按行读取 -> JSON -> 对象
 * String line = bufferedReader.readLine();
 * ChatMessage message = gson.fromJson(line, ChatMessage.class);
 * }</pre>
 * <p><b>注意事项：</b>使用 JSON 方式时，{@code content} 的 {@link Object} 类型在反序列化后
 * 会退化为 {@code String} / {@code Double} / {@code LinkedHashMap} 等基础类型，
 * 无法还原为原始的自定义类。若需要传输富文本或复杂结构，建议将内容序列化为
 * <b>JSON 字符串后放入 {@code content}</b>，再在业务层二次解析。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class ChatMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /* ============================ 消息状态常量 ============================ */

    /** 待发送（消息已入队，尚未发送）。 */
    public static final int STATUS_SEND_PENDING = 0;

    /** 发送成功（已成功送达服务器 / 对端）。 */
    public static final int STATUS_SEND_SUCCESS = 1;

    /** 发送失败（网络异常或对端不可达）。 */
    public static final int STATUS_SEND_FAILED = 2;

    /** 已接收（对端已成功收取）。 */
    public static final int STATUS_RECEIVED = 3;

    /** 已读（接收方已查看，可用于“已读回执”场景）。 */
    public static final int STATUS_READ = 4;

    /* ============================ 字段定义 ============================ */

    /** 消息类型，决定本条消息的语义与路由方式。 */
    private MessageType type;

    /** 发送者 QQ 号。 */
    private String senderId;

    /**
     * 接收者 QQ 号；当 {@code type} 为 {@link MessageType#GROUP_CHAT} 时，
     * 该字段表示群号。
     */
    private String receiverId;

    /**
     * 消息正文，类型为 {@link Object} 以便扩展。
     * 可存放纯文本（{@link String}），也可存放 JSON 字符串以支持富文本 / 结构化内容。
     */
    private Object content;

    /** 发送时间戳（毫秒，Unix epoch time）。 */
    private long timestamp;

    /**
     * 消息状态，取值见本类定义的 {@code STATUS_*} 常量，例如：
     * {@link #STATUS_SEND_SUCCESS}、{@link #STATUS_SEND_FAILED}。
     */
    private int status;

    /**
     * 服务端分配的消息 ID（对应 {@code messages.msg_id}）。
     *
     * <p>改造前消息转发纯属「内存过一手」，接收端无从知道这条消息在数据库里的
     * 主键，也就无法回传「已读到哪一条」。补上该字段后，接收方才能发
     * {@code MSG_READ_REQ} 上报已读位点。</p>
     */
    private Long msgId;

    /**
     * 客户端消息 ID，用于<b>幂等去重</b>与消息回执匹配。
     *
     * <p>客户端发送时为每条消息生成一个唯一串，服务端据 {@code uk_client_msg}
     * 唯一索引保证重发不会产生重复记录，并在 {@code MSG_ACK} 中原样回传，
     * 使前端能把「乐观渲染的本地气泡」替换为已落库的正式消息。</p>
     */
    private String clientMsgId;

    /* ============================ 构造器 ============================ */

    /**
     * 无参构造器。
     *
     * <p>该构造器为反序列化框架（Java 序列化、Gson / Jackson）及反射调用所必需，
     * 请勿删除。构造时会将 {@link #timestamp} 初始化为当前时间戳。</p>
     */
    public ChatMessage() {
        this.timestamp = System.currentTimeMillis();
    }

    /**
     * 便捷构造器（时间戳自动取当前时间，状态默认 {@link #STATUS_SEND_PENDING}）。
     *
     * @param type       消息类型
     * @param senderId   发送者 QQ 号
     * @param receiverId 接收者 QQ 号（群聊为群号）
     * @param content    消息正文
     */
    public ChatMessage(MessageType type, String senderId, String receiverId, Object content) {
        this(type, senderId, receiverId, content,
                System.currentTimeMillis(), STATUS_SEND_PENDING);
    }

    /**
     * 全参构造器。
     *
     * @param type       消息类型
     * @param senderId   发送者 QQ 号
     * @param receiverId 接收者 QQ 号（群聊为群号）
     * @param content    消息正文
     * @param timestamp  发送时间戳（毫秒）
     * @param status     消息状态（见 {@code STATUS_*} 常量）
     */
    public ChatMessage(MessageType type, String senderId, String receiverId, Object content,
                       long timestamp, int status) {
        this.type = type;
        this.senderId = senderId;
        this.receiverId = receiverId;
        this.content = content;
        this.timestamp = timestamp;
        this.status = status;
    }

    /* ============================ Getter / Setter ============================ */

    public MessageType getType() {
        return type;
    }

    public void setType(MessageType type) {
        this.type = type;
    }

    public String getSenderId() {
        return senderId;
    }

    public void setSenderId(String senderId) {
        this.senderId = senderId;
    }

    public String getReceiverId() {
        return receiverId;
    }

    public void setReceiverId(String receiverId) {
        this.receiverId = receiverId;
    }

    public Object getContent() {
        return content;
    }

    public void setContent(Object content) {
        this.content = content;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public int getStatus() {
        return status;
    }

    public void setStatus(int status) {
        this.status = status;
    }

    public Long getMsgId() {
        return msgId;
    }

    public void setMsgId(Long msgId) {
        this.msgId = msgId;
    }

    public String getClientMsgId() {
        return clientMsgId;
    }

    public void setClientMsgId(String clientMsgId) {
        this.clientMsgId = clientMsgId;
    }

    /* ============================ 业务辅助方法 ============================ */

    /**
     * 将消息正文安全地转换为字符串。
     *
     * @return 若 {@code content} 为 {@code null} 返回 {@code null}；
     *         若为 {@link String} 直接返回；否则调用 {@link String#valueOf(Object)}。
     */
    public String getContentAsString() {
        if (content == null) {
            return null;
        }
        return content instanceof String ? (String) content : String.valueOf(content);
    }

    /**
     * 判断是否为群聊消息。
     *
     * @return 当 {@code type == MessageType.GROUP_CHAT} 时为 {@code true}
     */
    public boolean isGroupChat() {
        return MessageType.GROUP_CHAT == type;
    }

    /* ============================ Object 方法 ============================ */

    @Override
    public String toString() {
        return "ChatMessage{"
                + "type=" + type
                + ", senderId='" + senderId + '\''
                + ", receiverId='" + receiverId + '\''
                + ", content=" + content
                + ", timestamp=" + timestamp
                + ", status=" + status
                + ", msgId=" + msgId
                + ", clientMsgId='" + clientMsgId + '\''
                + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ChatMessage that = (ChatMessage) o;
        return timestamp == that.timestamp
                && status == that.status
                && type == that.type
                && Objects.equals(senderId, that.senderId)
                && Objects.equals(receiverId, that.receiverId)
                && Objects.equals(content, that.content)
                && Objects.equals(msgId, that.msgId)
                && Objects.equals(clientMsgId, that.clientMsgId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, senderId, receiverId, content, timestamp, status, msgId, clientMsgId);
    }

    /* ============================ Builder ============================ */

    /**
     * 获取一个 {@link Builder}，用于以流式风格构造 {@link ChatMessage}。
     *
     * @return 一个新的 Builder 实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@link ChatMessage} 的流式构造器。
     *
     * <p>默认值：{@code timestamp = 当前时间}，{@code status = STATUS_SEND_PENDING}。</p>
     */
    public static final class Builder {

        private MessageType type;
        private String senderId;
        private String receiverId;
        private Object content;
        private long timestamp = System.currentTimeMillis();
        private int status = STATUS_SEND_PENDING;
        private Long msgId;
        private String clientMsgId;

        private Builder() {
        }

        public Builder type(MessageType type) {
            this.type = type;
            return this;
        }

        public Builder senderId(String senderId) {
            this.senderId = senderId;
            return this;
        }

        public Builder receiverId(String receiverId) {
            this.receiverId = receiverId;
            return this;
        }

        public Builder content(Object content) {
            this.content = content;
            return this;
        }

        public Builder timestamp(long timestamp) {
            this.timestamp = timestamp;
            return this;
        }

        public Builder status(int status) {
            this.status = status;
            return this;
        }

        public Builder msgId(Long msgId) {
            this.msgId = msgId;
            return this;
        }

        public Builder clientMsgId(String clientMsgId) {
            this.clientMsgId = clientMsgId;
            return this;
        }

        /**
         * 构建 {@link ChatMessage} 实例。
         *
         * @return 构建完成的消息对象
         */
        public ChatMessage build() {
            ChatMessage message = new ChatMessage(type, senderId, receiverId, content, timestamp, status);
            message.setMsgId(msgId);
            message.setClientMsgId(clientMsgId);
            return message;
        }
    }
}

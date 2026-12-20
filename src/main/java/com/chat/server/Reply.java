package com.chat.server;

import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.util.ErrorCode;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 响应发送助手（Reply）。
 *
 * <p>改造前每个处理器都手写一遍「构造 ChatMessage → 设置 senderId=0 →
 * try/catch IOException → 打日志」，重复且容易漏掉异常处理。本类把这套样板
 * 收敛成几个静态方法，让处理器只关心业务载荷。</p>
 *
 * <p>所有发送失败都只记录日志、不向上抛出：发送失败意味着对端连接已断开，
 * 而断开本身会由连接层清理会话，处理器继续抛异常只会产生噪音日志。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class Reply {

    private static final Logger LOGGER = Logger.getLogger(Reply.class.getName());

    /** 服务端系统账号。 */
    public static final String SYSTEM_SENDER = "0";

    private Reply() {
    }

    /**
     * 发送结构化载荷（自动 JSON 序列化）。
     *
     * @param context    目标连接上下文
     * @param type       响应消息类型
     * @param receiverId 接收者 QQ 号（可为 {@code null}）
     * @param payload    载荷对象
     */
    public static void send(ChannelContext context, MessageType type, String receiverId, Object payload) {
        sendRaw(context, type, receiverId, Json.toJson(payload));
    }

    /**
     * 发送原始 JSON 载荷。
     *
     * @param context    目标连接上下文
     * @param type       响应消息类型
     * @param receiverId 接收者 QQ 号（可为 {@code null}）
     * @param json       已经序列化好的 JSON 文本
     */
    public static void sendRaw(ChannelContext context, MessageType type, String receiverId, String json) {
        if (context == null) {
            return;
        }
        ChatMessage message = ChatMessage.builder()
                .type(type)
                .senderId(SYSTEM_SENDER)
                .receiverId(receiverId != null ? receiverId : "")
                .clientMsgId(context.requestTag())
                .content(json)
                .build();
        try {
            context.send(message);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "发送 " + type + " 响应失败（连接可能已断开）", e);
        }
    }

    /**
     * 发送只带成功标志的响应。
     *
     * @param context    目标连接上下文
     * @param type       响应消息类型
     * @param receiverId 接收者 QQ 号
     */
    public static void ok(ChannelContext context, MessageType type, String receiverId) {
        sendRaw(context, type, receiverId, Json.ok());
    }

    /**
     * 发送成功响应并附带业务字段。
     *
     * @param context    目标连接上下文
     * @param type       响应消息类型
     * @param receiverId 接收者 QQ 号
     * @param payload    额外字段（会被 JSON 序列化后合并进 payload 对象）
     */
    public static void success(ChannelContext context, MessageType type, String receiverId, JsonObject payload) {
        JsonObject body = payload == null ? new JsonObject() : payload;
        body.addProperty("success", true);
        sendRaw(context, type, receiverId, body.toString());
    }

    /**
     * 发送业务失败响应。
     *
     * @param context    目标连接上下文
     * @param type       响应消息类型
     * @param receiverId 接收者 QQ 号
     * @param errorCode  错误码
     * @param message    面向用户的提示（为 {@code null} 时使用错误码默认文案）
     */
    public static void failure(ChannelContext context, MessageType type, String receiverId,
                               ErrorCode errorCode, String message) {
        JsonObject body = new JsonObject();
        body.addProperty("success", false);
        body.addProperty("code", errorCode.name());
        body.addProperty("numericCode", errorCode.getCode());
        body.addProperty("message", message != null ? message : errorCode.getDefaultMessage());
        sendRaw(context, type, receiverId, body.toString());
    }

    /**
     * 发送通用错误帧（{@link MessageType#ERROR}）。
     *
     * <p>用于「请求还没有对应响应类型」或「需要主动通知客户端失败」的场景，
     * 例如限流、未登录、内部异常。</p>
     *
     * @param context   目标连接上下文
     * @param errorCode 错误码
     * @param message   面向用户的提示（为 {@code null} 时使用默认文案）
     */
    public static void error(ChannelContext context, ErrorCode errorCode, String message) {
        if (context == null) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("code", errorCode.name());
        body.addProperty("numericCode", errorCode.getCode());
        body.addProperty("message", message != null ? message : errorCode.getDefaultMessage());
        sendRaw(context, MessageType.ERROR, context.getCurrentUserId(), body.toString());
    }
}

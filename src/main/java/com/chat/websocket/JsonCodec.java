package com.chat.websocket;

import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * WebSocket 与 {@link ChatMessage} 之间的 JSON 编解码器（JsonCodec）。
 *
 * <p>浏览器与 WebSocket 网关之间使用 JSON 文本帧通信，帧结构对应 {@link ChatMessage}：
 * {@code type / senderId / receiverId / content / timestamp / status}。其中 {@code content}
 * 在线上统一为<b>字符串</b>：结构化载荷（登录/注册）以 JSON 字符串承载，纯文本（私聊）
 * 直接以字符串承载，由业务处理器二次解析。</p>
 *
 * @author java-socket-chat
 * @since 1.1.0
 */
public final class JsonCodec {

    static final int MAX_INPUT = 64 * 1024;
    private JsonCodec() {
    }

    /**
     * 将消息对象序列化为 JSON 文本帧。
     *
     * @param message 消息对象
     * @return JSON 字符串
     */
    public static String toJson(ChatMessage message) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", message.getType() == null ? null : message.getType().name());
        obj.addProperty("senderId", message.getSenderId());
        obj.addProperty("receiverId", message.getReceiverId());
        obj.addProperty("timestamp", message.getTimestamp());
        obj.addProperty("status", message.getStatus());
        obj.addProperty("msgId", message.getMsgId());
        obj.addProperty("clientMsgId", message.getClientMsgId());
        obj.addProperty("content", message.getContentAsString());
        return obj.toString();
    }

    /**
     * 将 JSON 文本帧解析为消息对象。
     *
     * @param json JSON 字符串
     * @return 解析出的消息对象；若格式非法则返回 {@code null}
     */
    public static ChatMessage toChatMessage(String json) {
        if (json == null || json.length() > MAX_INPUT || json.trim().isEmpty()) {
            return null;
        }
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            MessageType type = MessageType.fromName(readString(obj, "type"));
            JsonElement body = obj.get("content");
            if ((type == MessageType.PRIVATE_CHAT || type == MessageType.GROUP_CHAT)
                    && (body == null || !body.isJsonPrimitive() || !body.getAsJsonPrimitive().isString())) return null;
            if (body != null && !body.isJsonNull() && !body.isJsonObject()
                    && (!body.isJsonPrimitive() || !body.getAsJsonPrimitive().isString())) return null;
            for (String field : new String[]{"timestamp", "status", "msgId"}) {
                if (!obj.has(field) || obj.get(field).isJsonNull()) continue;
                JsonElement number = obj.get(field);
                if (!number.isJsonPrimitive() || !number.getAsJsonPrimitive().isNumber()
                        || !number.getAsString().matches("[0-9]{1,19}")) return null;
            }
            return ChatMessage.builder()
                    .type(type)
                    .senderId(readString(obj, "senderId"))
                    .receiverId(readString(obj, "receiverId"))
                    .content(elementToContent(obj.get("content")))
                    .timestamp(readLong(obj, "timestamp", System.currentTimeMillis()))
                    .status(readInt(obj, "status", 0))
                    .msgId(readNullableLong(obj, "msgId"))
                    .clientMsgId(readString(obj, "clientMsgId"))
                    .build();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 读取可为空的长整型字段。
     *
     * <p>不能用 {@code getAsLong()} 直接读取：当字段为 {@code null} 或非数字时
     * Gson 会抛异常，而这两个字段在多数消息里本就是空值。</p>
     *
     * @param obj JSON 对象
     * @param key 字段名
     * @return 字段值；缺失/为 null/非法时返回 {@code null}
     */
    private static Long readNullableLong(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
            return null;
        }
        try {
            return e.getAsLong();
        } catch (NumberFormatException | UnsupportedOperationException ex) {
            return null;
        }
    }

    /**
     * 读取字符串字段。
     */
    private static String readString(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || e.isJsonNull()) return null;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString() || e.getAsString().length() > 64)
            throw new IllegalArgumentException("invalid field");
        return e.getAsString();
    }

    private static long readLong(JsonObject obj, String key, long defaultValue) {
        JsonElement e = obj.get(key);
        return (e == null || e.isJsonNull()) ? defaultValue : e.getAsLong();
    }

    private static int readInt(JsonObject obj, String key, int defaultValue) {
        JsonElement e = obj.get(key);
        return (e == null || e.isJsonNull()) ? defaultValue : e.getAsInt();
    }

    /** Chat frames must be text. Object payloads are accepted for control frames only. */
    private static String elementToContent(JsonElement value) {
        if (value == null || value.isJsonNull()) return null;
        return value.isJsonPrimitive() ? value.getAsString() : value.toString();
    }
}

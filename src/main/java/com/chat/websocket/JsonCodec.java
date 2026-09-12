package com.chat.websocket;

import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;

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
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            return ChatMessage.builder()
                    .type(MessageType.fromName(readString(obj, "type")))
                    .senderId(readString(obj, "senderId"))
                    .receiverId(readString(obj, "receiverId"))
                    .content(elementToContent(obj.get("content")))
                    .timestamp(readLong(obj, "timestamp", System.currentTimeMillis()))
                    .status(readInt(obj, "status", 0))
                    .msgId(readNullableLong(obj, "msgId"))
                    .clientMsgId(readString(obj, "clientMsgId"))
                    .build();
        } catch (JsonSyntaxException | IllegalStateException e) {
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
        return (e == null || e.isJsonNull()) ? null : e.getAsString();
    }

    private static long readLong(JsonObject obj, String key, long defaultValue) {
        JsonElement e = obj.get(key);
        return (e == null || e.isJsonNull()) ? defaultValue : e.getAsLong();
    }

    private static int readInt(JsonObject obj, String key, int defaultValue) {
        JsonElement e = obj.get(key);
        return (e == null || e.isJsonNull()) ? defaultValue : e.getAsInt();
    }

    /**
     * 将浏览器发来的 content 元素转换为 Java 对象。
     *
     * <p>字符串原样保留（私聊文本）；布尔/数字保留其原始类型；
     * 对象/数组转换为 JSON 字符串（登录/注册载荷，供处理器二次解析）。</p>
     */
    private static Object elementToContent(JsonElement e) {
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (e.isJsonPrimitive()) {
            JsonPrimitive p = e.getAsJsonPrimitive();
            if (p.isString()) {
                return p.getAsString();
            }
            if (p.isBoolean()) {
                return p.getAsBoolean();
            }
            if (p.isNumber()) {
                return p.getAsNumber();
            }
        }
        return e.toString();
    }
}

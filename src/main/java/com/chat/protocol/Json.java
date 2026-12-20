package com.chat.protocol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * JSON 编解码助手（Json）。
 *
 * <p>整个项目共用一个 {@link Gson} 实例，避免在每个处理器里 {@code new Gson()}
 * （Gson 实例是线程安全的，反复创建只会浪费内存并让配置分散）。</p>
 *
 * <p>同时注册了 {@link LocalDateTime} 的 ISO-8601 适配器，使时间字段在前端
 * 可以直接被 {@code new Date(...)} 解析，而不需要约定一套私有格式。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class Json {

    /** 时间字段统一使用的格式（ISO-8601，本地时区）。 */
    public static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 全局共享的 Gson 实例。 */
    public static final Gson GSON = new GsonBuilder()
            .registerTypeAdapter(LocalDateTime.class,
                    (com.google.gson.JsonSerializer<LocalDateTime>) (src, type, ctx) ->
                            src == null ? null : new com.google.gson.JsonPrimitive(src.format(TIME_FORMAT)))
            .registerTypeAdapter(LocalDateTime.class,
                    (com.google.gson.JsonDeserializer<LocalDateTime>) (json, type, ctx) ->
                            json == null || json.isJsonNull()
                                    ? null
                                    : LocalDateTime.parse(json.getAsString(), TIME_FORMAT))
            .serializeNulls()
            .create();

    private Json() {
    }

    /**
     * 对象 → JSON 字符串。
     *
     * @param value 任意对象
     * @return JSON 字符串
     */
    public static String toJson(Object value) {
        return GSON.toJson(value);
    }

    /**
     * JSON 字符串 → 对象。
     *
     * @param json JSON 文本
     * @param type 目标类型
     * @param <T>  目标类型
     * @return 反序列化结果；输入为空或格式非法时返回 {@code null}
     */
    public static <T> T fromJson(String json, Class<T> type) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            return GSON.fromJson(json, type);
        } catch (JsonSyntaxException e) {
            return null;
        }
    }

    /**
     * JSON 字符串 → {@link JsonObject}。
     *
     * @param json JSON 文本
     * @return JSON 对象；输入为空、非对象或格式非法时返回 {@code null}
     */
    public static JsonObject parseObject(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(json);
            return element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (JsonSyntaxException | IllegalStateException e) {
            return null;
        }
    }

    /**
     * 读取字符串字段（缺省或为 null 时返回默认值）。
     *
     * @param object       JSON 对象
     * @param key          字段名
     * @param defaultValue 默认值
     * @return 字段值或默认值
     */
    public static String readString(JsonObject object, String key, String defaultValue) {
        if (object == null) {
            return defaultValue;
        }
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("expected text");
        }
        String value = element.getAsString();
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    /**
     * 读取长整型字段。
     *
     * @param object       JSON 对象
     * @param key          字段名
     * @param defaultValue 默认值
     * @return 字段值或默认值
     */
    public static Long readLong(JsonObject object, String key, Long defaultValue) {
        if (object == null) {
            return defaultValue;
        }
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsString().matches("-?[0-9]{1,19}")) {
            throw new IllegalArgumentException("expected an integer");
        }
        return Long.valueOf(element.getAsString());
    }

    /**
     * 读取布尔字段。
     *
     * @param object       JSON 对象
     * @param key          字段名
     * @param defaultValue 默认值
     * @return 字段值或默认值
     */
    public static boolean readBoolean(JsonObject object, String key, boolean defaultValue) {
        if (object == null) {
            return defaultValue;
        }
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("expected a boolean");
        }
        return element.getAsBoolean();
    }

    /**
     * 构造一个只含 {@code success} 标志的简单载荷。
     *
     * @param success 是否成功
     * @return JSON 文本
     */
    public static String simple(boolean success) {
        JsonObject object = new JsonObject();
        object.addProperty("success", success);
        return object.toString();
    }

    /**
     * 构造成功载荷。
     *
     * @return JSON 文本 {@code {"success":true}}
     */
    public static String ok() {
        return simple(true);
    }
}

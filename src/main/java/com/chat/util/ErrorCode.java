package com.chat.util;

/**
 * 统一错误码（ErrorCode）。
 *
 * <p>改造前所有失败都只是把一句中文字符串塞进 {@code message} 字段，前端无法
 * 区分「未登录」与「参数错误」，也无法做差异化处理（例如遇到未登录时跳登录页、
 * 遇到限流时自动退避重试）。本枚举把错误语义显式化，并给出与 HTTP 语义一致的
 * 数字码，便于与 REST 网关对接时直接映射。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public enum ErrorCode {

    /** 请求格式非法（JSON 无法解析、缺少必要字段结构）。 */
    INVALID_REQUEST(400, "请求格式错误"),

    /** 未认证：尚未登录或令牌失效。 */
    UNAUTHENTICATED(401, "请先登录"),

    /** 无权限：已登录但无权操作目标资源（如处理他人的好友申请）。 */
    FORBIDDEN(403, "无权执行该操作"),

    FRIEND_REQUIRED(1001, "请先互加好友"),

    /** 目标不存在。 */
    NOT_FOUND(404, "目标不存在"),

    /** 状态冲突（如重复申请、重复添加）。 */
    CONFLICT(409, "操作冲突，请刷新后重试"),

    /** 参数校验未通过（长度、格式、取值范围等）。 */
    VALIDATION_FAILED(422, "参数校验未通过"),

    /** 触发限流。 */
    RATE_LIMITED(429, "操作过于频繁，请稍后再试"),

    /** 服务端内部错误。 */
    INTERNAL_ERROR(500, "服务器内部错误"),

    /** 依赖的存储或外部服务暂时不可用。 */
    SERVICE_UNAVAILABLE(503, "服务暂时不可用，请稍后重试");

    /** 与 HTTP 语义对齐的数字码。 */
    private final int code;

    /** 默认中文提示，便于前端在不做映射时也能展示可读信息。 */
    private final String defaultMessage;

    ErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    /**
     * @return 数字错误码
     */
    public int getCode() {
        return code;
    }

    /**
     * @return 默认提示文案
     */
    public String getDefaultMessage() {
        return defaultMessage;
    }

    /**
     * 按数字码反查枚举。
     *
     * @param code 数字码
     * @return 对应枚举；未匹配返回 {@code null}
     */
    public static ErrorCode fromCode(int code) {
        for (ErrorCode value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        return null;
    }
}

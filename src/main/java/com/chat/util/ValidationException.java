package com.chat.util;

/**
 * 业务校验异常（ValidationException）。
 *
 * <p>携带 {@link ErrorCode}，让「校验失败」不再是一句无结构的字符串。
 * 处理器捕获后可直接把错误码与提示回传客户端；未被捕获时也不会导致进程崩溃，
 * 而是由路由层统一转成错误帧。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class ValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 关联的错误码。 */
    private final ErrorCode errorCode;

    /**
     * 以默认文案构造。
     *
     * @param errorCode 错误码
     */
    public ValidationException(ErrorCode errorCode) {
        super(errorCode.getDefaultMessage());
        this.errorCode = errorCode;
    }

    /**
     * 以自定义文案构造。
     *
     * @param errorCode 错误码
     * @param message   面向用户的提示
     */
    public ValidationException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /**
     * @return 关联的错误码
     */
    public ErrorCode getErrorCode() {
        return errorCode;
    }
}

package com.chat.util;

import java.util.regex.Pattern;

/**
 * 输入校验工具（Validator）。
 *
 * <p>改造前的处理器只做「是否为空」判断，任何超长字符串、控制字符、非法账号格式
 * 都可以直达数据库。本类把校验规则集中起来，既可复用又便于测试。</p>
 *
 * <p>所有方法在失败时抛出 {@link ValidationException}，并携带
 * {@link ErrorCode#VALIDATION_FAILED}，由上层统一转成错误帧。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class Validator {

    /** 账号（QQ 号）允许的字符：数字、字母、下划线，长度 1..20。 */
    private static final Pattern QQ_ID_PATTERN = Pattern.compile("^[0-9A-Za-z_]{1,20}$");

    /** 消息正文长度上限（字符数）。 */
    public static final int MAX_CONTENT_LENGTH = 4000;

    /** 昵称长度上限（与数据库 nickname VARCHAR(50) 对齐）。 */
    public static final int MAX_NICKNAME_LENGTH = 50;

    /** 个性签名长度上限（与数据库 signature VARCHAR(255) 对齐）。 */
    public static final int MAX_SIGNATURE_LENGTH = 255;

    /** 头像 URL 长度上限（与数据库 avatar_url VARCHAR(255) 对齐）。 */
    public static final int MAX_AVATAR_LENGTH = 255;

    /** 客户端消息 ID 长度上限（与 uk_client_msg VARCHAR(64) 对齐）。 */
    public static final int MAX_CLIENT_MSG_ID_LENGTH = 64;

    /** 群名长度上限。 */
    public static final int MAX_GROUP_NAME_LENGTH = 50;

    private Validator() {
    }

    /**
     * 校验必填，并去除首尾空白。
     *
     * @param value 原始值
     * @param field 字段名（用于提示）
     * @return 去空白后的值
     * @throws ValidationException 为空时抛出
     */
    public static String requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, field + "不能为空");
        }
        return value.trim();
    }

    /**
     * 校验长度上限。
     *
     * @param value    值（可为 {@code null}）
     * @param max      最大长度
     * @param field    字段名
     * @return 原值
     * @throws ValidationException 超长时抛出
     */
    public static String requireMaxLength(String value, int max, String field) {
        if (value != null && value.length() > max) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED,
                    field + "长度不能超过 " + max + " 个字符");
        }
        return value;
    }

    /**
     * 校验账号格式。
     *
     * @param qqId 账号
     * @return 去空白后的账号
     * @throws ValidationException 格式非法时抛出
     */
    public static String requireQqId(String qqId) {
        String value = requireText(qqId, "账号");
        if (!QQ_ID_PATTERN.matcher(value).matches()) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED,
                    "账号只能包含数字、字母、下划线，且长度为 1-20");
        }
        return value;
    }

    /** Single-line fields have no control codes. Preserve emoji sequences and internal spaces. */
    public static String singleLine(String value, int limit, String field, boolean required) {
        if (value == null && !required) return null;
        String raw = value == null ? "" : value;
        if (!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(raw)
                || raw.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                || cp == 0x2028 || cp == 0x2029 || cp >= 0x202a && cp <= 0x202e || cp >= 0x2066 && cp <= 0x2069)) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, field + "不能包含换行或控制字符");
        }
        if (invisible(raw)) {
            if (required) throw new ValidationException(ErrorCode.VALIDATION_FAILED, field + "不能为空");
            return "";
        }
        return requireMaxLength(raw.strip(), limit, field);
    }

    private static boolean invisible(String text) {
        return text.codePoints().allMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                || Character.getType(cp) == Character.FORMAT);
    }

    /** A higher registration minimum should not lock existing users out. Never trim passwords. */
    public static String loginPassword(String password) {
        if (password == null || password.isEmpty()) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "密码不能为空");
        }
        if (password.length() > 64 || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(password)) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "密码含有无效字符或长度超过 64 位");
        }
        return password;
    }

    public static String requirePassword(String password) {
        loginPassword(password);
        if (invisible(password) || password.codePoints().anyMatch(Character::isISOControl)) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "密码不能全为空白或包含控制字符");
        }
        int min = com.chat.config.ProjectConfig.passwordMinLength();
        if (password.length() < min) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "密码长度不能少于 " + min + " 位");
        }
        return password;
    }

    /**
     * 校验并清洗聊天正文：拒绝空白、限制长度、剔除控制字符（保留换行与制表符）。
     *
     * @param content 正文
     * @return 清洗后的正文
     * @throws ValidationException 非法时抛出
     */
    public static String requireMessageContent(String content) {
        String value = requireText(content, "消息内容");
        requireMaxLength(value, MAX_CONTENT_LENGTH, "消息内容");
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\n' || c == '\t' || c == '\r' || !Character.isISOControl(c)) {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        if (cleaned.isBlank() || cleaned.codePoints().allMatch(cp -> Character.isSpaceChar(cp) || Character.isWhitespace(cp))) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "消息内容不能为空");
        }
        if (!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(cleaned)) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "消息含有无效字符");
        }
        return cleaned;
    }

    /**
     * 校验客户端消息 ID（可选字段）。
     *
     * @param clientMsgId 客户端消息 ID
     * @return 原值（可为 {@code null}）
     * @throws ValidationException 超长时抛出
     */
    public static String checkClientMsgId(String clientMsgId) {
        if (clientMsgId != null && (clientMsgId.isBlank() || clientMsgId.chars().anyMatch(Character::isISOControl)
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(clientMsgId))) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "客户端发送编号格式不正确");
        }
        return requireMaxLength(clientMsgId, MAX_CLIENT_MSG_ID_LENGTH, "客户端消息 ID");
    }

    /**
     * 限定数字在指定区间内。
     *
     * @param value 原始值
     * @param min   下限（含）
     * @param max   上限（含）
     * @param field 字段名
     * @return 收敛后的值
     */
    public static int clamp(int value, int min, int max, String field) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }
}

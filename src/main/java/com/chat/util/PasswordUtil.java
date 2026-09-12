package com.chat.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 密码工具类（PasswordUtil）。
 *
 * <p>使用 SHA-256 对密码做单向哈希，避免明文落库。注册时调用 {@link #hash(String)}
 * 存储哈希值，登录时调用 {@link #verify(String, String)} 比对。</p>
 *
 * <p><b>说明：</b>生产环境建议使用带盐的 BCrypt / Argon2 等慢哈希算法以抵抗彩虹表
 * 与暴力破解；此处为保持项目零额外依赖，采用 JDK 自带的 SHA-256 作为演示实现。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public final class PasswordUtil {

    /** 哈希算法。 */
    private static final String ALGORITHM = "SHA-256";

    private PasswordUtil() {
    }

    /**
     * 计算明文密码的 SHA-256 十六进制哈希。
     *
     * @param rawPassword 明文密码
     * @return 64 位十六进制哈希串
     */
    public static String hash(String rawPassword) {
        try {
            MessageDigest md = MessageDigest.getInstance(ALGORITHM);
            byte[] digest = md.digest(rawPassword.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("不支持的哈希算法: " + ALGORITHM, e);
        }
    }

    /**
     * 校验明文密码是否与已存储的哈希值匹配。
     *
     * @param rawPassword 用户输入的明文密码
     * @param hashed      数据库中存储的哈希值
     * @return 匹配返回 {@code true}
     */
    public static boolean verify(String rawPassword, String hashed) {
        if (hashed == null || rawPassword == null) {
            return false;
        }
        return hashed.equalsIgnoreCase(hash(rawPassword));
    }

    /**
     * 将字节数组转为小写十六进制字符串。
     */
    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}

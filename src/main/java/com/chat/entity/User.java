package com.chat.entity;

import java.time.LocalDateTime;

/**
 * 用户实体类（Entity）。
 *
 * <p>对应数据库表 {@code users}，映射仿 QQ 系统中的用户账号信息。</p>
 *
 * <p>字段命名遵循 Java 驼峰规范，与数据库下划线列名一一对应：
 * {@code qq_id} ↔ {@link #qqId}、{@code avatar_url} ↔ {@link #avatarUrl}、
 * {@code created_at} ↔ {@link #createdAt}。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class User {

    /** 在线状态：离线。 */
    public static final int STATUS_OFFLINE = 0;

    /** 在线状态：在线。 */
    public static final int STATUS_ONLINE = 1;

    /** 在线状态：隐身。 */
    public static final int STATUS_INVISIBLE = 2;

    /** 在线状态：忙碌。 */
    public static final int STATUS_BUSY = 3;

    /** QQ 号（主键）。 */
    private String qqId;

    /** 昵称。 */
    private String nickname;

    /** 登录密码（加密/哈希后存储，切勿明文落库）。 */
    private String password;

    /** 头像 URL。 */
    private String avatarUrl;

    /** 个性签名。 */
    private String signature;

    /** 在线状态，取值见 {@code STATUS_*} 常量。 */
    private int status;

    /** 注册时间。 */
    private LocalDateTime createdAt;

    /** 无参构造器（反射 / ORM / 反序列化需要）。 */
    public User() {
    }

    /**
     * 全参构造器。
     */
    public User(String qqId, String nickname, String password, String avatarUrl,
                String signature, int status, LocalDateTime createdAt) {
        this.qqId = qqId;
        this.nickname = nickname;
        this.password = password;
        this.avatarUrl = avatarUrl;
        this.signature = signature;
        this.status = status;
        this.createdAt = createdAt;
    }

    public String getQqId() {
        return qqId;
    }

    public void setQqId(String qqId) {
        this.qqId = qqId;
    }

    public String getNickname() {
        return nickname;
    }

    public void setNickname(String nickname) {
        this.nickname = nickname;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getAvatarUrl() {
        return avatarUrl;
    }

    public void setAvatarUrl(String avatarUrl) {
        this.avatarUrl = avatarUrl;
    }

    public String getSignature() {
        return signature;
    }

    public void setSignature(String signature) {
        this.signature = signature;
    }

    public int getStatus() {
        return status;
    }

    public void setStatus(int status) {
        this.status = status;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "User{"
                + "qqId='" + qqId + '\''
                + ", nickname='" + nickname + '\''
                + ", password='" + password + '\''
                + ", avatarUrl='" + avatarUrl + '\''
                + ", signature='" + signature + '\''
                + ", status=" + status
                + ", createdAt=" + createdAt
                + '}';
    }
}

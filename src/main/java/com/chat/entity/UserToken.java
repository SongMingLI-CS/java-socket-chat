package com.chat.entity;

import java.time.LocalDateTime;

/**
 * 登录令牌实体类（Entity）。
 *
 * <p>对应数据库表 {@code user_tokens}。用于「记住我」场景：登录成功后服务端
 * 下发一个随机 token 并落库，客户端只保存 token 而非口令；重连时用 token
 * 换取会话，并通过滑动续期延长有效期。这样即便客户端本地存储被读取，
 * 泄露的也只是一个可随时作废的凭据，而不是用户的登录口令。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class UserToken {

    /** 令牌字符串（主键）。 */
    private String token;

    /** 所属用户 QQ 号。 */
    private String qqId;

    /** 过期时间。 */
    private LocalDateTime expireAt;

    public UserToken() {
    }

    /**
     * 全参构造器。
     *
     * @param token    令牌
     * @param qqId     所属用户
     * @param expireAt 过期时间
     */
    public UserToken(String token, String qqId, LocalDateTime expireAt) {
        this.token = token;
        this.qqId = qqId;
        this.expireAt = expireAt;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getQqId() {
        return qqId;
    }

    public void setQqId(String qqId) {
        this.qqId = qqId;
    }

    public LocalDateTime getExpireAt() {
        return expireAt;
    }

    public void setExpireAt(LocalDateTime expireAt) {
        this.expireAt = expireAt;
    }

    /**
     * 判断令牌是否已过期。
     *
     * @return 已过期或未设置过期时间返回 {@code true}
     */
    public boolean isExpired() {
        return expireAt == null || expireAt.isBefore(LocalDateTime.now());
    }

    @Override
    public String toString() {
        return "UserToken{qqId='" + qqId + "', expireAt=" + expireAt + '}';
    }
}

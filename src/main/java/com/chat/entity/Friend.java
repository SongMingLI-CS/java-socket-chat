package com.chat.entity;

import java.time.LocalDateTime;

/**
 * 好友关系实体类（Entity）。
 *
 * <p>对应数据库表 {@code friends}，记录用户与好友之间的单向关系。</p>
 *
 * <p>注意：本表记录的是<b>单向</b>关系（{@code user_id} 的好友列表中有 {@code friend_id}）。
 * 若要表示“互为好友”，需要在两个方向上各存在一条记录，
 * 且 {@code (user_id, friend_id)} 受联合唯一索引约束，防止重复添加。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class Friend {

    /** 主键（自增）。 */
    private Long id;

    /** 用户 QQ 号（外键，引用 {@code users.qq_id}）。 */
    private String userId;

    /** 好友 QQ 号（外键，引用 {@code users.qq_id}）。 */
    private String friendId;

    /** 好友备注。 */
    private String remark;

    /** 添加时间。 */
    private LocalDateTime createdAt;

    /** 无参构造器。 */
    public Friend() {
    }

    /**
     * 全参构造器。
     */
    public Friend(Long id, String userId, String friendId, String remark, LocalDateTime createdAt) {
        this.id = id;
        this.userId = userId;
        this.friendId = friendId;
        this.remark = remark;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getFriendId() {
        return friendId;
    }

    public void setFriendId(String friendId) {
        this.friendId = friendId;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "Friend{"
                + "id=" + id
                + ", userId='" + userId + '\''
                + ", friendId='" + friendId + '\''
                + ", remark='" + remark + '\''
                + ", createdAt=" + createdAt
                + '}';
    }
}

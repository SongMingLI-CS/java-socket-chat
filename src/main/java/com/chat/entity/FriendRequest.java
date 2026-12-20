package com.chat.entity;

import java.time.LocalDateTime;

/**
 * 好友申请实体类（Entity）。
 *
 * <p>对应数据库表 {@code friend_requests}。改造前「加好友」是单向立即生效，
 * 任何人都能直接把别人加入自己的好友列表；引入申请表后必须经过
 * 「申请 → 对方同意」两个步骤，权限边界清晰。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class FriendRequest {

    /** 状态：待处理。 */
    public static final int STATUS_PENDING = 0;

    /** 状态：已同意。 */
    public static final int STATUS_ACCEPTED = 1;

    /** 状态：已拒绝。 */
    public static final int STATUS_REJECTED = 2;

    /** 申请 ID（主键，自增）。 */
    private Long id;

    /** 申请人 QQ 号。 */
    private String fromId;
    private String note;

    public String getNote() { return note; }
    public void setNote(String value) { note = value; }

    /** 接收人 QQ 号。 */
    private String toId;

    /** 状态：见 {@code STATUS_*} 常量。 */
    private int status = STATUS_PENDING;

    /** 申请时间。 */
    private LocalDateTime createdAt;

    /** 处理时间。 */
    private LocalDateTime updatedAt;

    /** 申请人昵称（联表查询补充，非本表字段）。 */
    private String fromNickname;

    /** 接收人昵称（联表查询补充，非本表字段）。 */
    private String toNickname;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getFromId() {
        return fromId;
    }

    public void setFromId(String fromId) {
        this.fromId = fromId;
    }

    public String getToId() {
        return toId;
    }

    public void setToId(String toId) {
        this.toId = toId;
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

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getFromNickname() {
        return fromNickname;
    }

    public void setFromNickname(String fromNickname) {
        this.fromNickname = fromNickname;
    }

    public String getToNickname() {
        return toNickname;
    }

    public void setToNickname(String toNickname) {
        this.toNickname = toNickname;
    }

    /**
     * 状态中文描述，便于前端直接展示。
     *
     * @return 中文状态
     */
    public String statusText() {
        switch (status) {
            case STATUS_ACCEPTED:
                return "已同意";
            case STATUS_REJECTED:
                return "已拒绝";
            default:
                return "待处理";
        }
    }

    @Override
    public String toString() {
        return "FriendRequest{id=" + id + ", from='" + fromId + "', to='" + toId
                + "', status=" + status + '}';
    }
}

package com.chat.entity;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 群实体类（Entity）。
 *
 * <p>对应数据库表 {@code chat_groups}。协议中早已声明
 * {@link com.chat.protocol.MessageType#GROUP_CHAT}，但改造前既无建表也无处理器，
 * 属于「只在枚举里存在」的未完成能力；本类与 {@code GroupMember} 一起补齐数据模型。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class ChatGroup {

    /** 群号（主键，自增）。 */
    private Long groupId;

    /** 群名称。 */
    private String name;

    /** 群主 QQ 号。 */
    private String ownerId;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 成员 QQ 号列表（联表查询补充，非本表字段）。 */
    private List<String> memberIds;

    /** 成员数量（联表聚合补充，非本表字段）。 */
    private int memberCount;
    private long membershipId;
    private long visibleAfterMsgId;

    public long getMembershipId() { return membershipId; }
    public void setMembershipId(long value) { membershipId = value; }
    public long getVisibleAfterMsgId() { return visibleAfterMsgId; }
    public void setVisibleAfterMsgId(long value) { visibleAfterMsgId = value; }

    public Long getGroupId() {
        return groupId;
    }

    public void setGroupId(Long groupId) {
        this.groupId = groupId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public List<String> getMemberIds() {
        return memberIds;
    }

    public void setMemberIds(List<String> memberIds) {
        this.memberIds = memberIds;
    }

    public int getMemberCount() {
        return memberCount;
    }

    public void setMemberCount(int memberCount) {
        this.memberCount = memberCount;
    }

    @Override
    public String toString() {
        return "ChatGroup{groupId=" + groupId + ", name='" + name + "', owner='" + ownerId + '\'' + '}';
    }
}

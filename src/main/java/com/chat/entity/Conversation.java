package com.chat.entity;

import java.time.LocalDateTime;

/**
 * 会话摘要实体类（Conversation）。
 *
 * <p>它<b>不对应任何物理表</b>，而是由 {@code messages} 聚合查询得出的
 * 「会话列表」行：每个对端一条，携带最后一条消息与未读数，再叠加
 * {@code conv_state} 中的置顶/隐藏标记。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class Conversation {

    /** 对端标识（QQ 号或群号）。 */
    private String peerId;

    /** 对端昵称（群聊为群名）。 */
    private String peerName;

    /** 对端头像 URL。 */
    private String avatarUrl;

    /** 最后一条消息的 ID。 */
    private Long lastMsgId;

    /** 最后一条消息正文（会话列表预览）。 */
    private String lastContent;

    /** 最后一条消息是否由当前用户发出。 */
    private boolean lastFromMe;

    /** 最后一条消息时间。 */
    private LocalDateTime lastTime;

    /** 未读条数。 */
    private int unreadCount;

    /** 是否置顶。 */
    private boolean pinned;

    /** 是否为群会话。 */
    private boolean group;

    /** 对端是否在线（私聊有效）。 */
    private boolean peerOnline;
    private boolean hidden;
    private boolean muted;
    private long firstUnreadId;
    private String lastAuthor;
    private long membershipId;

    public long getMembershipId() { return membershipId; }
    public void setMembershipId(long value) { membershipId = value; }

    public boolean isHidden() { return hidden; }
    public void setHidden(boolean value) { hidden = value; }
    public boolean isMuted() { return muted; }
    public void setMuted(boolean value) { muted = value; }
    public long getFirstUnreadId() { return firstUnreadId; }
    public void setFirstUnreadId(long value) { firstUnreadId = value; }
    public String getLastAuthor() { return lastAuthor; }
    public void setLastAuthor(String value) { lastAuthor = value; }

    public String getPeerId() {
        return peerId;
    }

    public void setPeerId(String peerId) {
        this.peerId = peerId;
    }

    public String getPeerName() {
        return peerName;
    }

    public void setPeerName(String peerName) {
        this.peerName = peerName;
    }

    public String getAvatarUrl() {
        return avatarUrl;
    }

    public void setAvatarUrl(String avatarUrl) {
        this.avatarUrl = avatarUrl;
    }

    public Long getLastMsgId() {
        return lastMsgId;
    }

    public void setLastMsgId(Long lastMsgId) {
        this.lastMsgId = lastMsgId;
    }

    public String getLastContent() {
        return lastContent;
    }

    public void setLastContent(String lastContent) {
        this.lastContent = lastContent;
    }

    public boolean isLastFromMe() {
        return lastFromMe;
    }

    public void setLastFromMe(boolean lastFromMe) {
        this.lastFromMe = lastFromMe;
    }

    public LocalDateTime getLastTime() {
        return lastTime;
    }

    public void setLastTime(LocalDateTime lastTime) {
        this.lastTime = lastTime;
    }

    public int getUnreadCount() {
        return unreadCount;
    }

    public void setUnreadCount(int unreadCount) {
        this.unreadCount = unreadCount;
    }

    public boolean isPinned() {
        return pinned;
    }

    public void setPinned(boolean pinned) {
        this.pinned = pinned;
    }

    public boolean isGroup() {
        return group;
    }

    public void setGroup(boolean group) {
        this.group = group;
    }

    public boolean isPeerOnline() {
        return peerOnline;
    }

    public void setPeerOnline(boolean peerOnline) {
        this.peerOnline = peerOnline;
    }

    @Override
    public String toString() {
        return "Conversation{peer='" + peerId + "', unread=" + unreadCount + ", pinned=" + pinned + '}';
    }
}

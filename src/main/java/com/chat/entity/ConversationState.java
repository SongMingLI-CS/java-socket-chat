package com.chat.entity;

/**
 * 会话个性化状态实体类（Entity）。
 *
 * <p>对应数据库表 {@code conv_state}：记录「某个用户对某个会话」的私有视图状态
 * （置顶 / 隐藏）。之所以独立成表而不写进 {@code messages}，是因为这些标记
 * 只对会话主人本人有意义，属于用户偏好而非消息内容。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class ConversationState {

    /** 用户 QQ 号（会话主人）。 */
    private String userId;

    /** 对端账号或群号。 */
    private String peerId;

    /** 是否置顶。 */
    private boolean pinned;

    /** 是否隐藏（删除会话）。 */
    private boolean hidden;

    public ConversationState() {
    }

    /**
     * 构造器。
     *
     * @param userId 会话主人
     * @param peerId 对端
     */
    public ConversationState(String userId, String peerId) {
        this.userId = userId;
        this.peerId = peerId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getPeerId() {
        return peerId;
    }

    public void setPeerId(String peerId) {
        this.peerId = peerId;
    }

    public boolean isPinned() {
        return pinned;
    }

    public void setPinned(boolean pinned) {
        this.pinned = pinned;
    }

    public boolean isHidden() {
        return hidden;
    }

    public void setHidden(boolean hidden) {
        this.hidden = hidden;
    }

    @Override
    public String toString() {
        return "ConversationState{peer='" + peerId + "', pinned=" + pinned + ", hidden=" + hidden + '}';
    }
}

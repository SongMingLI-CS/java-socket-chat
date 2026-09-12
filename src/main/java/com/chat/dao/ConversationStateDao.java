package com.chat.dao;

import com.chat.entity.ConversationState;
import com.chat.util.DBUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 会话个性化状态数据访问对象（ConversationStateDao）。
 *
 * <p>封装 {@code conv_state} 表的读写，支持置顶 / 取消置顶 / 隐藏（删除会话）/
 * 恢复显示。写入使用 {@code INSERT ... ON DUPLICATE KEY UPDATE} 的 upsert 语义，
 * 保证同一 {@code (user_id, peer_id)} 只存在一行，避免并发下的重复插入。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class ConversationStateDao {

    private static final Logger LOGGER = Logger.getLogger(ConversationStateDao.class.getName());

    /**
     * 查询某用户的全部会话个性化状态。
     *
     * @param userId 用户 QQ 号
     * @return 对端 ID → 状态 的映射（可能为空，不会返回 {@code null}）
     */
    public Map<String, ConversationState> findByUser(String userId) {
        String sql = "SELECT user_id, peer_id, pinned, hidden FROM conv_state WHERE user_id = ?";
        Map<String, ConversationState> result = new HashMap<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ConversationState state = new ConversationState();
                    state.setUserId(rs.getString("user_id"));
                    state.setPeerId(rs.getString("peer_id"));
                    state.setPinned(rs.getBoolean("pinned"));
                    state.setHidden(rs.getBoolean("hidden"));
                    result.put(state.getPeerId(), state);
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询会话状态失败: userId=" + userId, e);
        }
        return result;
    }

    /**
     * 写入/更新会话的置顶与隐藏标记。
     *
     * @param userId 用户 QQ 号
     * @param peerId 对端账号或群号
     * @param pinned 置顶标记（{@code null} 表示不修改该字段）
     * @param hidden 隐藏标记（{@code null} 表示不修改该字段）
     * @return 成功返回 {@code true}
     */
    public boolean apply(String userId, String peerId, Boolean pinned, Boolean hidden) {
        boolean pinValue = pinned != null && pinned;
        boolean hiddenValue = hidden != null && hidden;
        String sql = "INSERT INTO conv_state (user_id, peer_id, pinned, hidden) VALUES (?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE "
                + (pinned != null ? "pinned = ?, " : "")
                + (hidden != null ? "hidden = ?" : "peer_id = peer_id");
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, userId);
            ps.setString(index++, peerId);
            ps.setBoolean(index++, pinValue);
            ps.setBoolean(index++, hiddenValue);
            if (pinned != null) {
                ps.setBoolean(index++, pinValue);
            }
            if (hidden != null) {
                ps.setBoolean(index, hiddenValue);
            }
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "更新会话状态失败: " + userId + "/" + peerId, e);
            return false;
        }
    }

    /**
     * 删除某条会话记录（仅移除个性化标记，不影响消息本身）。
     *
     * @param userId 用户 QQ 号
     * @param peerId 对端
     * @return 受影响行数
     */
    public int delete(String userId, String peerId) {
        String sql = "DELETE FROM conv_state WHERE user_id = ? AND peer_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, peerId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "删除会话状态失败", e);
            return 0;
        }
    }
}

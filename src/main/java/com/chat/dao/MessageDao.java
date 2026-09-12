package com.chat.dao;

import com.chat.entity.Conversation;
import com.chat.entity.Message;
import com.chat.util.DBUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 聊天记录数据访问对象（MessageDao）。
 *
 * <p>围绕 {@code messages} 表提供「写入 / 游标分页读取 / 已读标记 / 会话聚合」四类能力。
 * 这是把「页面看起来能聊天」升级为「刷新后记录仍在」的关键一环。</p>
 *
 * <h2>为什么历史查询用游标（{@code beforeMsgId}）而不是 {@code OFFSET}？</h2>
 * <p>{@code LIMIT 30 OFFSET 10000} 需要扫描并丢弃前 10000 行，翻深页时代价线性增长；
 * 而 {@code WHERE msg_id < ? ORDER BY msg_id DESC LIMIT 30} 可沿主键索引直接定位起点，
 * 代价恒定，且不会因期间有新消息插入而出现重复或漏行。</p>
 *
 * <h2>幂等写入</h2>
 * <p>{@link #save(Message)} 使用
 * {@code ON DUPLICATE KEY UPDATE msg_id = LAST_INSERT_ID(msg_id)} 配合
 * {@code uk_client_msg} 唯一键：同一 {@code clientMsgId} 重发时不新增行，
 * 而是返回既有行主键，从而在「客户端自动重试」场景下保证恰好入库一次。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class MessageDao {

    private static final Logger LOGGER = Logger.getLogger(MessageDao.class.getName());

    /** 单次历史查询允许返回的最大条数，防止客户端传入超大 limit 拖垮数据库。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 默认每页条数。 */
    public static final int DEFAULT_PAGE_SIZE = 30;

    /**
     * 保存一条聊天记录，返回数据库分配的消息 ID。
     *
     * @param message 消息实体（{@code fromId}/{@code toId}/{@code content} 必填）
     * @return 落库后的 {@code msg_id}；失败返回 {@code -1}
     */
    public long save(Message message) {
        String sql = "INSERT INTO messages "
                + "(from_id, to_id, content, client_msg_id, msg_type, send_time, is_read) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE msg_id = LAST_INSERT_ID(msg_id)";
        LocalDateTime sendTime = message.getSendTime() != null ? message.getSendTime() : LocalDateTime.now();
        try (Connection conn = DBUtil.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, message.getFromId());
                ps.setString(2, message.getToId());
                ps.setString(3, message.getContent());
                ps.setString(4, message.getClientMsgId());
                ps.setString(5, message.getMsgType() == null ? Message.TYPE_PRIVATE : message.getMsgType());
                ps.setTimestamp(6, Timestamp.valueOf(sendTime));
                ps.setBoolean(7, message.isRead());
                ps.executeUpdate();
            }
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT LAST_INSERT_ID()")) {
                if (rs.next()) {
                    long id = rs.getLong(1);
                    message.setMsgId(id);
                    message.setSendTime(sendTime);
                    return id;
                }
            }
            return -1L;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "保存聊天记录失败: " + message, e);
            return -1L;
        }
    }

    /**
     * 查询两个用户之间的历史消息（游标分页，返回结果按时间升序）。
     *
     * @param userId      当前用户 QQ 号
     * @param peerId      对端 QQ 号
     * @param beforeMsgId 只取 {@code msg_id < beforeMsgId} 的记录；{@code null} 表示取最新一页
     * @param limit       本页条数，会被限制在 {@code [1, MAX_PAGE_SIZE]}
     * @return 按发送时间升序排列的消息列表（可能为空）
     */
    public List<Message> findHistory(String userId, String peerId, Long beforeMsgId, int limit) {
        int pageSize = clampLimit(limit);
        String sql = "SELECT msg_id, from_id, to_id, content, client_msg_id, msg_type, send_time, is_read "
                + "FROM messages "
                + "WHERE ((from_id = ? AND to_id = ?) OR (from_id = ? AND to_id = ?)) "
                + (beforeMsgId != null ? "AND msg_id < ? " : "")
                + "ORDER BY msg_id DESC LIMIT ?";
        List<Message> messages = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, userId);
            ps.setString(index++, peerId);
            ps.setString(index++, peerId);
            ps.setString(index++, userId);
            if (beforeMsgId != null) {
                ps.setLong(index++, beforeMsgId);
            }
            ps.setInt(index, pageSize);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    messages.add(mapRow(rs));
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询历史消息失败: " + userId + " <-> " + peerId, e);
        }
        // 上面按 msg_id 倒序取「最近 N 条」，返回给前端时翻转为升序，便于直接追加渲染
        Collections.reverse(messages);
        return messages;
    }

    /**
     * 把页大小收敛到合法区间。
     *
     * @param limit 请求的页大小
     * @return 合法页大小
     */
    private static int clampLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(limit, MAX_PAGE_SIZE);
    }

    /**
     * 将结果集当前行映射为 {@link Message}。
     */
    private Message mapRow(ResultSet rs) throws SQLException {
        Message message = new Message();
        message.setMsgId(rs.getLong("msg_id"));
        message.setFromId(rs.getString("from_id"));
        message.setToId(rs.getString("to_id"));
        message.setContent(rs.getString("content"));
        message.setClientMsgId(rs.getString("client_msg_id"));
        message.setMsgType(rs.getString("msg_type"));
        Timestamp sendTime = rs.getTimestamp("send_time");
        if (sendTime != null) {
            message.setSendTime(sendTime.toLocalDateTime());
        }
        message.setRead(rs.getBoolean("is_read"));
        return message;
    }

    /* ==================== 已读与未读 ==================== */

    /**
     * 把某人发给我、且 {@code msg_id <= upToMsgId} 的消息标记为已读。
     *
     * @param userId    当前用户（接收方）
     * @param peerId    对端（发送方）
     * @param upToMsgId 已读到的最大消息 ID
     * @return 受影响行数
     */
    public int markRead(String userId, String peerId, long upToMsgId) {
        String sql = "UPDATE messages SET is_read = 1 "
                + "WHERE to_id = ? AND from_id = ? AND is_read = 0 AND msg_id <= ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, peerId);
            ps.setLong(3, upToMsgId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "标记消息已读失败: " + peerId, e);
            return 0;
        }
    }

    /**
     * 统计某人对我的未读消息数。
     *
     * @param userId 当前用户
     * @param peerId 对端
     * @return 未读条数
     */
    public int countUnread(String userId, String peerId) {
        String sql = "SELECT COUNT(*) AS c FROM messages WHERE to_id = ? AND from_id = ? AND is_read = 0";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, peerId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt("c") : 0;
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "统计未读数失败: " + peerId, e);
            return 0;
        }
    }

    /**
     * 统计我的全部未读消息数（用于底部导航角标）。
     *
     * @param userId 当前用户
     * @return 未读总条数
     */
    public int countUnreadTotal(String userId) {
        String sql = "SELECT COUNT(*) AS c FROM messages WHERE to_id = ? AND is_read = 0";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt("c") : 0;
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "统计总未读数失败: " + userId, e);
            return 0;
        }
    }

    /**
     * 聚合出当前用户的会话列表（每个对端取最后一条消息 + 未读数）。
     *
     * @param userId 当前用户
     * @return 会话列表（未排序，由调用方结合置顶状态排序）
     */
    public List<Conversation> findConversations(String userId) {
        String sql = "SELECT t.peer AS peer_id, t.last_id AS last_id, "
                + "       m.from_id AS from_id, m.content AS content, m.msg_type AS msg_type, "
                + "       m.send_time AS send_time, "
                + "       (SELECT COUNT(*) FROM messages u "
                + "         WHERE u.to_id = ? AND u.from_id = t.peer AND u.is_read = 0) AS unread "
                + "FROM (SELECT MAX(msg_id) AS last_id, "
                + "             IF(from_id = ?, to_id, from_id) AS peer "
                + "      FROM messages "
                + "      WHERE from_id = ? OR to_id = ? "
                + "      GROUP BY peer) t "
                + "JOIN messages m ON m.msg_id = t.last_id";
        List<Conversation> conversations = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, userId);
            ps.setString(3, userId);
            ps.setString(4, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Conversation conversation = new Conversation();
                    conversation.setPeerId(rs.getString("peer_id"));
                    conversation.setLastMsgId(rs.getLong("last_id"));
                    conversation.setLastFromMe(userId.equals(rs.getString("from_id")));
                    conversation.setLastContent(rs.getString("content"));
                    conversation.setUnreadCount(rs.getInt("unread"));
                    conversation.setGroup(Message.TYPE_GROUP.equals(rs.getString("msg_type")));
                    Timestamp sendTime = rs.getTimestamp("send_time");
                    if (sendTime != null) {
                        conversation.setLastTime(sendTime.toLocalDateTime());
                    }
                    conversations.add(conversation);
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "聚合会话列表失败: " + userId, e);
        }
        return conversations;
    }

    /**
     * 统计表中消息总数（供健康检查与运维观测使用）。
     *
     * @return 消息总数
     */
    public long countAll() {
        String sql = "SELECT COUNT(*) AS c FROM messages";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong("c") : 0L;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "统计消息总数失败", e);
            return 0L;
        }
    }

    /* ==================== 群聊历史 ==================== */

    /**
     * 查询群聊历史消息（游标分页，返回结果按时间升序）。
     *
     * @param groupId     群号
     * @param beforeMsgId 游标；{@code null} 表示取最新一页
     * @param limit       本页条数
     * @return 消息列表
     */
    public List<Message> findGroupHistory(long groupId, Long beforeMsgId, int limit) {
        int pageSize = clampLimit(limit);
        String sql = "SELECT msg_id, from_id, to_id, content, client_msg_id, msg_type, send_time, is_read "
                + "FROM messages WHERE to_id = ? AND msg_type = ? "
                + (beforeMsgId != null ? "AND msg_id < ? " : "")
                + "ORDER BY msg_id DESC LIMIT ?";
        List<Message> messages = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, String.valueOf(groupId));
            ps.setString(index++, Message.TYPE_GROUP);
            if (beforeMsgId != null) {
                ps.setLong(index++, beforeMsgId);
            }
            ps.setInt(index, pageSize);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    messages.add(mapRow(rs));
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询群历史消息失败: groupId=" + groupId, e);
        }
        Collections.reverse(messages);
        return messages;
    }

    /* ==================== 冷数据归档 ==================== */

    /**
     * 把「已读且较早」的消息批量搬入归档表并从主表删除。
     *
     * <p>三步在同一事务内完成：先按条件选出本批 {@code msg_id} 区间，
     * 再 {@code INSERT IGNORE ... SELECT} 写入归档表，最后按同一区间删除主表行。
     * 由于插入与删除使用完全相同的区间条件，不存在「已插入归档但主表未删」
     * 或「主表已删但归档未插入」的数据丢失窗口；失败则整体回滚。</p>
     *
     * @param olderThan  归档早于该时间的消息
     * @param batchLimit 单批最大条数（1..5000），避免一次锁住过多行
     * @return 实际归档（并从主表删除）的条数
     */
    public int archiveReadMessages(LocalDateTime olderThan, int batchLimit) {
        int limit = Math.max(1, Math.min(batchLimit, 5000));
        try (Connection conn = DBUtil.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<Long> ids = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT msg_id FROM messages WHERE is_read = 1 AND send_time < ? "
                                + "ORDER BY msg_id LIMIT ?")) {
                    ps.setTimestamp(1, Timestamp.valueOf(olderThan));
                    ps.setInt(2, limit);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            ids.add(rs.getLong("msg_id"));
                        }
                    }
                }
                if (ids.isEmpty()) {
                    conn.commit();
                    return 0;
                }
                long minId = Collections.min(ids);
                long maxId = Collections.max(ids);
                try (PreparedStatement insert = conn.prepareStatement(
                        "INSERT IGNORE INTO messages_archive "
                                + "(msg_id, from_id, to_id, content, client_msg_id, msg_type, send_time, is_read) "
                                + "SELECT msg_id, from_id, to_id, content, client_msg_id, msg_type, send_time, is_read "
                                + "FROM messages WHERE msg_id BETWEEN ? AND ? AND is_read = 1 AND send_time < ?")) {
                    insert.setLong(1, minId);
                    insert.setLong(2, maxId);
                    insert.setTimestamp(3, Timestamp.valueOf(olderThan));
                    insert.executeUpdate();
                }
                int deleted;
                try (PreparedStatement delete = conn.prepareStatement(
                        "DELETE FROM messages WHERE msg_id BETWEEN ? AND ? AND is_read = 1 AND send_time < ?")) {
                    delete.setLong(1, minId);
                    delete.setLong(2, maxId);
                    delete.setTimestamp(3, Timestamp.valueOf(olderThan));
                    deleted = delete.executeUpdate();
                }
                conn.commit();
                return deleted;
            } catch (SQLException e) {
                conn.rollback();
                LOGGER.log(Level.WARNING, "归档聊天记录失败，已回滚本批", e);
                return 0;
            } finally {
                // 归还连接前恢复自动提交，避免污染池中连接的会话状态
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "归档聊天记录失败（获取连接或复位事务）", e);
            return 0;
        }
    }
}


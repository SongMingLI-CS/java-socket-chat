package com.chat.dao;

import com.chat.entity.FriendRequest;
import com.chat.util.DBUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 好友申请数据访问对象（FriendRequestDao）。
 *
 * <p>封装 {@code friend_requests} 表的读写。与改造前的「直接双向建好友」相比，
 * 申请流程引入了明确的状态机：{@code 0 待处理 → 1 已同意 / 2 已拒绝}，
 * 并且只有<b>接收方</b>才能改动状态，从而杜绝「任意用户把别人塞进自己好友列表」
 * 这类越权写入。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class FriendRequestDao {

    private static final Logger LOGGER = Logger.getLogger(FriendRequestDao.class.getName());

    /** 列表查询最大返回条数上限。 */
    private static final int MAX_LIST_SIZE = 200;

    /**
     * 创建一条好友申请。
     *
     * @param request 申请实体（{@code fromId}/{@code toId} 必填）
     * @return 新申请的 ID；失败返回 {@code -1}
     */
    public long create(FriendRequest request) {
        String sql = "INSERT INTO friend_requests (from_id, to_id, status, created_at) VALUES (?, ?, ?, ?)";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, request.getFromId());
            ps.setString(2, request.getToId());
            ps.setInt(3, FriendRequest.STATUS_PENDING);
            ps.setTimestamp(4, Timestamp.valueOf(
                    request.getCreatedAt() != null ? request.getCreatedAt() : LocalDateTime.now()));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    long id = keys.getLong(1);
                    request.setId(id);
                    return id;
                }
            }
            return -1L;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "创建好友申请失败: " + request, e);
            return -1L;
        }
    }

    /**
     * 是否存在待处理的申请（同一方向）。
     *
     * @param fromId 申请人
     * @param toId   接收人
     * @return 存在返回 {@code true}
     */
    public boolean hasPending(String fromId, String toId) {
        String sql = "SELECT 1 FROM friend_requests WHERE from_id = ? AND to_id = ? AND status = 0";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fromId);
            ps.setString(2, toId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询待处理申请失败", e);
            return false;
        }
    }

    /**
     * 查询我收到的申请（联表带出申请人昵称）。
     *
     * @param userId      当前用户
     * @param onlyPending 只返回待处理的
     * @param limit       最大条数
     * @return 申请列表，按申请时间倒序
     */
    public List<FriendRequest> findReceived(String userId, boolean onlyPending, int limit) {
        String sql = "SELECT r.id, r.from_id, r.to_id, r.status, r.created_at, r.updated_at, "
                + "       u.nickname AS from_nickname "
                + "FROM friend_requests r JOIN users u ON u.qq_id = r.from_id "
                + "WHERE r.to_id = ? " + (onlyPending ? "AND r.status = 0 " : "")
                + "ORDER BY r.id DESC LIMIT ?";
        List<FriendRequest> list = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setInt(2, clamp(limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs, true, false));
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询收到的申请失败: " + userId, e);
        }
        return list;
    }

    /**
     * 收敛列表长度上限。
     */
    private static int clamp(int limit) {
        return Math.max(1, Math.min(limit, MAX_LIST_SIZE));
    }

    /**
     * 查询我发出的申请（联表带出接收人昵称）。
     *
     * @param userId 当前用户
     * @param limit  最大条数
     * @return 申请列表，按申请时间倒序
     */
    public List<FriendRequest> findSent(String userId, int limit) {
        String sql = "SELECT r.id, r.from_id, r.to_id, r.status, r.created_at, r.updated_at, "
                + "       u.nickname AS to_nickname "
                + "FROM friend_requests r JOIN users u ON u.qq_id = r.to_id "
                + "WHERE r.from_id = ? ORDER BY r.id DESC LIMIT ?";
        List<FriendRequest> list = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setInt(2, clamp(limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs, false, true));
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询已发申请失败: " + userId, e);
        }
        return list;
    }

    /**
     * 按 ID 查询申请。
     *
     * @param id 申请 ID
     * @return 申请实体；不存在返回 {@code null}
     */
    public FriendRequest findById(long id) {
        String sql = "SELECT id, from_id, to_id, status, created_at, updated_at "
                + "FROM friend_requests WHERE id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRow(rs, false, false) : null;
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询好友申请失败: id=" + id, e);
            return null;
        }
    }

    /**
     * 更新申请状态。
     *
     * <p>SQL 中显式带上 {@code to_id = ?} 与 {@code status = 0} 条件，
     * 从数据层保证「只有接收方、且只处理尚未处理的申请」，即使上层逻辑有疏漏
     * 也无法越权改动他人申请。</p>
     *
     * @param id     申请 ID
     * @param toId   接收人（权限校验）
     * @param status 目标状态
     * @return 成功返回 {@code true}
     */
    public boolean updateStatus(long id, String toId, int status) {
        String sql = "UPDATE friend_requests SET status = ?, updated_at = ? "
                + "WHERE id = ? AND to_id = ? AND status = 0";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, status);
            ps.setTimestamp(2, Timestamp.valueOf(LocalDateTime.now()));
            ps.setLong(3, id);
            ps.setString(4, toId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "更新好友申请状态失败: id=" + id, e);
            return false;
        }
    }

    /**
     * 统计待处理的申请数（用于角标）。
     *
     * @param userId 当前用户
     * @return 待处理条数
     */
    public int countPending(String userId) {
        String sql = "SELECT COUNT(*) AS c FROM friend_requests WHERE to_id = ? AND status = 0";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt("c") : 0;
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "统计待处理申请失败", e);
            return 0;
        }
    }

    /**
     * 结果集 → 实体。
     *
     * @param rs           结果集
     * @param withFromName 是否读取 {@code from_nickname} 列
     * @param withToName   是否读取 {@code to_nickname} 列
     */
    private FriendRequest mapRow(ResultSet rs, boolean withFromName, boolean withToName)
            throws SQLException {
        FriendRequest request = new FriendRequest();
        request.setId(rs.getLong("id"));
        request.setFromId(rs.getString("from_id"));
        request.setToId(rs.getString("to_id"));
        request.setStatus(rs.getInt("status"));
        Timestamp created = rs.getTimestamp("created_at");
        if (created != null) {
            request.setCreatedAt(created.toLocalDateTime());
        }
        Timestamp updated = rs.getTimestamp("updated_at");
        if (updated != null) {
            request.setUpdatedAt(updated.toLocalDateTime());
        }
        if (withFromName) {
            request.setFromNickname(rs.getString("from_nickname"));
        }
        if (withToName) {
            request.setToNickname(rs.getString("to_nickname"));
        }
        return request;
    }
}

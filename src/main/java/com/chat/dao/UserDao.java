package com.chat.dao;

import com.chat.entity.User;
import com.chat.util.DBUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 用户数据访问对象（UserDao）。
 *
 * <p>封装对 {@code users} 表的查询操作，供登录鉴权等业务逻辑调用。
 * 遵循「DAO 层只负责数据访问、不掺杂业务逻辑」的原则。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class UserDao {

    private static final Logger LOGGER = Logger.getLogger(UserDao.class.getName());

    /**
     * 根据 QQ 号查询用户。
     *
     * @param qqId 用户 QQ 号
     * @return 匹配的 {@link User}；若不存在或查询异常则返回 {@code null}
     */
    public User findByQqId(String qqId) {
        String sql = "SELECT qq_id, nickname, password, avatar_url, signature, status, created_at "
                + "FROM users WHERE qq_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, qqId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapRow(rs);
                }
            }
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
        return null;
    }

    /**
     * 判断指定 QQ 号是否已被注册。
     *
     * @param qqId 用户 QQ 号
     * @return 已存在返回 {@code true}
     */
    public boolean exists(String qqId) {
        String sql = "SELECT 1 FROM users WHERE qq_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, qqId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    /**
     * 保存（注册）一个新用户。
     *
     * @param user 用户实体
     * @return 插入成功返回 {@code true}
     */
    public boolean save(User user) {
        String sql = "INSERT INTO users (qq_id, nickname, password, avatar_url, signature, status, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, user.getQqId());
            ps.setString(2, user.getNickname());
            ps.setString(3, user.getPassword());
            ps.setString(4, user.getAvatarUrl());
            ps.setString(5, user.getSignature());
            ps.setInt(6, user.getStatus());
            LocalDateTime createdAt = user.getCreatedAt() != null ? user.getCreatedAt() : LocalDateTime.now();
            ps.setTimestamp(7, Timestamp.valueOf(createdAt));
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            if (e.getErrorCode() == 1062) return false;
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    /**
     * 将结果集当前行映射为 {@link User} 对象。
     */
    public boolean upgradePassword(String id, String oldHash, String newHash) {
        return com.chat.db.Store.transaction(c -> com.chat.db.Store.update(c,
                "UPDATE users SET password=? WHERE qq_id=? AND BINARY password=BINARY ?", newHash, id, oldHash) == 1);
    }

    private User mapRow(ResultSet rs) throws SQLException {
        User user = new User();
        user.setQqId(rs.getString("qq_id"));
        user.setNickname(rs.getString("nickname"));
        user.setPassword(rs.getString("password"));
        user.setAvatarUrl(rs.getString("avatar_url"));
        user.setSignature(rs.getString("signature"));
        user.setStatus(rs.getInt("status"));
        Timestamp createdAt = rs.getTimestamp("created_at");
        if (createdAt != null) {
            user.setCreatedAt(createdAt.toLocalDateTime());
        }
        return user;
    }

    /* ==================== 状态维护 ==================== */

    /**
     * 更新用户的在线状态。
     *
     * <p>改造前 {@code users.status} 列从不被写入，始终是建表默认值 0，
     * 服务端在线态只存在于内存 {@code SessionManager} 中，导致该列完全不可信。
     * 现在登录/登出都会同步写库。</p>
     *
     * @param qqId   用户 QQ 号
     * @param status 目标状态，见 {@link User#STATUS_ONLINE} 等常量
     * @return 成功返回 {@code true}
     */
    public boolean updateStatus(String qqId, int status) {
        String sql = "UPDATE users SET status = ? WHERE qq_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, status);
            ps.setString(2, qqId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    /**
     * 把数据库中所有「在线/隐身/忙碌」的用户重置为离线。
     *
     * <p>服务启动时调用：进程重启意味着所有连接都不存在了，若不清零，
     * {@code users.status} 会残留上一次运行留下的在线标记。</p>
     *
     * @return 受影响行数
     */
    public int resetAllStatusToOffline() {
        String sql = "UPDATE users SET status = ? WHERE status <> ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, User.STATUS_OFFLINE);
            ps.setInt(2, User.STATUS_OFFLINE);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    /**
     * 更新用户资料（昵称 / 签名 / 头像）。
     *
     * <p>只允许修改这三个展示字段：口令与账号不在此接口范围内，
     * 避免「改资料」接口被滥用为越权改密通道。传 {@code null} 表示该字段不变。</p>
     *
     * @param qqId      用户 QQ 号
     * @param nickname  新昵称（可为 {@code null}）
     * @param signature 新签名（可为 {@code null}）
     * @param avatarUrl 新头像（可为 {@code null}）
     * @return 成功返回 {@code true}
     */
    public boolean updateProfile(String qqId, String nickname, String signature, String avatarUrl) {
        StringBuilder sql = new StringBuilder("UPDATE users SET ");
        List<Object> params = new ArrayList<>();
        if (nickname != null) {
            sql.append("nickname = ?, ");
            params.add(nickname);
        }
        if (signature != null) {
            sql.append("signature = ?, ");
            params.add(signature);
        }
        if (avatarUrl != null) {
            sql.append("avatar_url = ?, ");
            params.add(avatarUrl);
        }
        if (params.isEmpty()) {
            return false;
        }
        sql.setLength(sql.length() - 2);
        sql.append(" WHERE qq_id = ?");
        params.add(qqId);
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    /* ==================== 检索与统计 ==================== */

    /**
     * 按昵称或 QQ 号模糊检索用户（<b>服务端检索</b>）。
     *
     * <p>按字面片段匹配，账号中的下划线也必须真实存在。精确账号优先，
     * 其余按昵称和账号稳定排序。包含搜索的扫描成本仍需按实际人数测量。</p>
     *
     * @param keyword 关键字（昵称片段或 QQ 号片段）
     * @param limit   最大返回条数（1..100）
     * @return 匹配用户列表（不含口令），昵称升序
     */
    public List<User> search(String keyword, int limit) {
        int size = Math.max(1, Math.min(limit, 100));
        String sql = "SELECT qq_id, nickname, avatar_url, signature, status "
                + "FROM users WHERE nickname LIKE ? ESCAPE '!' OR qq_id LIKE ? ESCAPE '!' "
                + "ORDER BY (qq_id=?) DESC, nickname, qq_id LIMIT ?";
        List<User> users = new ArrayList<>();
        String pattern = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pattern);
            ps.setString(2, pattern);
            ps.setString(3, keyword);
            ps.setInt(4, size);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    users.add(mapProfileRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
        return users;
    }

    /**
     * 按 QQ 号批量查询用户资料（用于给会话列表补全昵称/头像）。
     *
     * <p>使用单条 {@code IN} 查询而非在循环里逐条查询，避免典型的 N+1 问题。</p>
     *
     * @param qqIds QQ 号集合
     * @return 用户资料列表（不含口令）
     */
    public List<User> findProfilesByIds(List<String> qqIds) {
        List<User> users = new ArrayList<>();
        if (qqIds == null || qqIds.isEmpty()) {
            return users;
        }
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < qqIds.size(); i++) {
            placeholders.append(i == 0 ? "?" : ",?");
        }
        String sql = "SELECT qq_id, nickname, avatar_url, signature, status FROM users "
                + "WHERE qq_id IN (" + placeholders + ")";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < qqIds.size(); i++) {
                ps.setString(i + 1, qqIds.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    users.add(mapProfileRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
        return users;
    }

    /**
     * 统计注册用户总数（供运维观测）。
     *
     * @return 用户总数
     */
    public long countAll() {
        String sql = "SELECT COUNT(*) AS c FROM users";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong("c") : 0L;
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    /**
     * 查询结果（不含口令列）→ 用户对象。
     */
    private User mapProfileRow(ResultSet rs) throws SQLException {
        User user = new User();
        user.setQqId(rs.getString("qq_id"));
        user.setNickname(rs.getString("nickname"));
        user.setAvatarUrl(rs.getString("avatar_url"));
        user.setSignature(rs.getString("signature"));
        user.setStatus(rs.getInt("status"));
        return user;
    }
}

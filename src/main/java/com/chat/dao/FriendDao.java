package com.chat.dao;

import com.chat.entity.User;
import com.chat.util.DBUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 好友关系数据访问对象（FriendDao）。
 *
 * <p>封装对 {@code friends} 表的读写。好友关系在表中以<b>单向</b>行存储，
 * “互为好友”需在两个方向各存在一条记录。本类提供成对的添加/删除操作，
 * 保证两个方向同步变化。</p>
 *
 * @author java-socket-chat
 * @since 1.2.0
 */
public class FriendDao {

    private static final Logger LOGGER = Logger.getLogger(FriendDao.class.getName());

    /**
     * 判断两个用户当前是否为好友（单向）。
     *
     * @param userId   用户 QQ 号
     * @param friendId 对方 QQ 号
     * @return 是好友返回 {@code true}
     */
    public boolean isFriend(String userId, String friendId) {
        String sql = "SELECT 1 FROM friends WHERE user_id = ? AND friend_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, friendId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询好友关系失败: " + userId + "->" + friendId, e);
            return false;
        }
    }

    /**
     * 建立双向好友关系（两个方向各插一条）。
     *
     * @param userId   用户 QQ 号
     * @param friendId 对方 QQ 号
     * @return 至少成功插入一条返回 {@code true}；已是好友或发生异常返回 {@code false}
     */
    public boolean addFriendship(String userId, String friendId) {
        if (isFriend(userId, friendId)) {
            return false;
        }
        String sql = "INSERT IGNORE INTO friends (user_id, friend_id) VALUES (?, ?)";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int rows = 0;
            ps.setString(1, userId);
            ps.setString(2, friendId);
            rows += ps.executeUpdate();
            ps.setString(1, friendId);
            ps.setString(2, userId);
            rows += ps.executeUpdate();
            return rows > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "添加好友失败: " + userId + "->" + friendId, e);
            return false;
        }
    }

    /**
     * 解除双向好友关系（删除两个方向的行）。
     *
     * @param userId   用户 QQ 号
     * @param friendId 对方 QQ 号
     * @return 删除成功返回 {@code true}
     */
    public boolean removeFriendship(String userId, String friendId) {
        String sql = "DELETE FROM friends WHERE user_id = ? AND friend_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, friendId);
            ps.executeUpdate();
            ps.setString(1, friendId);
            ps.setString(2, userId);
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "删除好友失败: " + userId + "->" + friendId, e);
            return false;
        }
    }

    /**
     * 查询某用户全部好友的 QQ 号（用于在线状态广播等）。
     *
     * @param userId 用户 QQ 号
     * @return 好友 QQ 号列表
     */
    public List<String> findFriendIds(String userId) {
        List<String> ids = new ArrayList<>();
        String sql = "SELECT friend_id FROM friends WHERE user_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString("friend_id"));
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询好友ID列表失败: userId=" + userId, e);
        }
        return ids;
    }

    /**
     * 查询某用户的全部好友资料（昵称/头像/签名等，联表 users）。
     *
     * @param userId 用户 QQ 号
     * @return 好友 {@link User} 资料列表（不含 password 语义字段）
     */
    public List<User> findFriendProfiles(String userId) {
        List<User> list = new ArrayList<>();
        String sql = "SELECT u.qq_id, u.nickname, u.avatar_url, u.signature, u.status "
                + "FROM friends f JOIN users u ON f.friend_id = u.qq_id "
                + "WHERE f.user_id = ? ORDER BY u.nickname";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    User u = new User();
                    u.setQqId(rs.getString("qq_id"));
                    u.setNickname(rs.getString("nickname"));
                    u.setAvatarUrl(rs.getString("avatar_url"));
                    u.setSignature(rs.getString("signature"));
                    u.setStatus(rs.getInt("status"));
                    list.add(u);
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询好友资料失败: userId=" + userId, e);
        }
        return list;
    }
}

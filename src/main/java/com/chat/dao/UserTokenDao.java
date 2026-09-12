package com.chat.dao;

import com.chat.entity.UserToken;
import com.chat.util.DBUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 登录令牌数据访问对象（UserTokenDao）。
 *
 * <p>封装 {@code user_tokens} 表的读写，支撑「记住我 / 免密重连」：客户端只保存
 * 服务端签发的随机 token，而不是用户口令；token 具备过期时间并支持滑动续期，
 * 用户主动登出时立即失效。</p>
 *
 * <p><b>为什么不直接把口令存在浏览器？</b>本地存储（localStorage / 文件）一旦被读取，
 * 口令就是长期有效的凭据，且用户在多个服务复用同一口令时会扩大影响面。
 * token 则可以单独作废、单独限时，风险显著更低。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class UserTokenDao {

    private static final Logger LOGGER = Logger.getLogger(UserTokenDao.class.getName());

    /**
     * 保存一个新令牌（同 token 冲突时覆盖）。
     *
     * @param token 令牌实体
     * @return 成功返回 {@code true}
     */
    public boolean save(UserToken token) {
        String sql = "INSERT INTO user_tokens (token, qq_id, expire_at) VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE qq_id = VALUES(qq_id), expire_at = VALUES(expire_at)";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, token.getToken());
            ps.setString(2, token.getQqId());
            ps.setTimestamp(3, Timestamp.valueOf(token.getExpireAt()));
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "保存登录令牌失败: " + token, e);
            return false;
        }
    }

    /**
     * 按令牌查询。
     *
     * @param token 令牌字符串
     * @return 令牌实体；不存在返回 {@code null}
     */
    public UserToken findByToken(String token) {
        String sql = "SELECT token, qq_id, expire_at FROM user_tokens WHERE token = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, token);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                UserToken entity = new UserToken();
                entity.setToken(rs.getString("token"));
                entity.setQqId(rs.getString("qq_id"));
                Timestamp expireAt = rs.getTimestamp("expire_at");
                if (expireAt != null) {
                    entity.setExpireAt(expireAt.toLocalDateTime());
                }
                return entity;
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询登录令牌失败", e);
            return null;
        }
    }

    /**
     * 滑动续期：把过期时间向后推。
     *
     * @param token    令牌
     * @param expireAt 新的过期时间
     * @return 成功返回 {@code true}
     */
    public boolean touch(String token, LocalDateTime expireAt) {
        String sql = "UPDATE user_tokens SET expire_at = ? WHERE token = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.valueOf(expireAt));
            ps.setString(2, token);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "登录令牌续期失败", e);
            return false;
        }
    }

    /**
     * 删除指定令牌（登出）。
     *
     * @param token 令牌
     * @return 受影响行数
     */
    public int deleteByToken(String token) {
        String sql = "DELETE FROM user_tokens WHERE token = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, token);
            return ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "删除登录令牌失败", e);
            return 0;
        }
    }

    /**
     * 删除某用户的全部令牌（例如「退出所有设备」或改密码后强制重新登录）。
     *
     * @param qqId 用户 QQ 号
     * @return 删除条数
     */
    public int deleteByUser(String qqId) {
        String sql = "DELETE FROM user_tokens WHERE qq_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, qqId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "删除用户令牌失败: " + qqId, e);
            return 0;
        }
    }

    /**
     * 清理已过期令牌（由定时任务调用，避免表无限增长）。
     *
     * @return 清理条数
     */
    public int deleteExpired() {
        String sql = "DELETE FROM user_tokens WHERE expire_at < ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now()));
            return ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "清理过期令牌失败", e);
            return 0;
        }
    }
}

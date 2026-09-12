package com.chat.dao;

import com.chat.entity.ChatGroup;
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
 * 群组数据访问对象（ChatGroupDao）。
 *
 * <p>封装 {@code chat_groups} 与 {@code group_members} 两张表。协议里早已声明
 * {@link com.chat.protocol.MessageType#GROUP_CHAT}，但改造前既没有建表也没有处理器，
 * 属于典型的「枚举里有、后端没有」的未完成能力；本类补齐数据链路。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public class ChatGroupDao {

    private static final Logger LOGGER = Logger.getLogger(ChatGroupDao.class.getName());

    /**
     * 创建群并把创建者与指定成员写入成员表（同一事务，失败整体回滚）。
     *
     * @param name      群名称
     * @param ownerId   群主 QQ 号
     * @param memberIds 邀请的成员 QQ 号（可为空，群主会自动加入）
     * @return 新群号；失败返回 {@code -1}
     */
    public long create(String name, String ownerId, List<String> memberIds) {
        String insertGroup = "INSERT INTO chat_groups (name, owner_id, created_at) VALUES (?, ?, ?)";
        String insertMember = "INSERT IGNORE INTO group_members (group_id, qq_id, joined_at) VALUES (?, ?, ?)";
        try (Connection conn = DBUtil.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long groupId;
                try (PreparedStatement ps = conn.prepareStatement(insertGroup, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, name);
                    ps.setString(2, ownerId);
                    ps.setTimestamp(3, Timestamp.valueOf(LocalDateTime.now()));
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            conn.rollback();
                            return -1L;
                        }
                        groupId = keys.getLong(1);
                    }
                }
                List<String> members = new ArrayList<>();
                members.add(ownerId);
                if (memberIds != null) {
                    for (String member : memberIds) {
                        if (member != null && !member.trim().isEmpty() && !members.contains(member)) {
                            members.add(member);
                        }
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(insertMember)) {
                    Timestamp now = Timestamp.valueOf(LocalDateTime.now());
                    for (String member : members) {
                        ps.setLong(1, groupId);
                        ps.setString(2, member);
                        ps.setTimestamp(3, now);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                conn.commit();
                return groupId;
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "创建群失败: name=" + name, e);
            return -1L;
        }
    }

    /**
     * 判断用户是否为群成员（发送群消息前的<b>权限校验</b>，
     * 防止向自己未加入的群投递消息）。
     *
     * @param groupId 群号
     * @param qqId    用户 QQ 号
     * @return 是成员返回 {@code true}
     */
    public boolean isMember(long groupId, String qqId) {
        String sql = "SELECT 1 FROM group_members WHERE group_id = ? AND qq_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, groupId);
            ps.setString(2, qqId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "校验群成员失败: groupId=" + groupId, e);
            return false;
        }
    }

    /**
     * 查询群成员 QQ 号列表（用于消息扇出）。
     *
     * @param groupId 群号
     * @return 成员列表
     */
    public List<String> findMemberIds(long groupId) {
        String sql = "SELECT qq_id FROM group_members WHERE group_id = ?";
        List<String> members = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, groupId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    members.add(rs.getString("qq_id"));
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询群成员失败: groupId=" + groupId, e);
        }
        return members;
    }

    /**
     * 查询某用户加入的全部群。
     *
     * @param userId 用户 QQ 号
     * @return 群列表（含成员数与群主），按群号升序
     */
    public List<ChatGroup> findGroupsOf(String userId) {
        String sql = "SELECT g.group_id, g.name, g.owner_id, g.created_at, "
                + "       (SELECT COUNT(*) FROM group_members c WHERE c.group_id = g.group_id) AS member_count "
                + "FROM chat_groups g "
                + "JOIN group_members m ON m.group_id = g.group_id "
                + "WHERE m.qq_id = ? ORDER BY g.group_id";
        List<ChatGroup> groups = new ArrayList<>();
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ChatGroup group = new ChatGroup();
                    group.setGroupId(rs.getLong("group_id"));
                    group.setName(rs.getString("name"));
                    group.setOwnerId(rs.getString("owner_id"));
                    Timestamp created = rs.getTimestamp("created_at");
                    if (created != null) {
                        group.setCreatedAt(created.toLocalDateTime());
                    }
                    group.setMemberCount(rs.getInt("member_count"));
                    groups.add(group);
                }
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询用户群列表失败: " + userId, e);
        }
        return groups;
    }

    /**
     * 查询单个群。
     *
     * @param groupId 群号
     * @return 群实体；不存在返回 {@code null}
     */
    public ChatGroup findById(long groupId) {
        String sql = "SELECT group_id, name, owner_id, created_at FROM chat_groups WHERE group_id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, groupId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                ChatGroup group = new ChatGroup();
                group.setGroupId(rs.getLong("group_id"));
                group.setName(rs.getString("name"));
                group.setOwnerId(rs.getString("owner_id"));
                Timestamp created = rs.getTimestamp("created_at");
                if (created != null) {
                    group.setCreatedAt(created.toLocalDateTime());
                }
                return group;
            }
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "查询群失败: groupId=" + groupId, e);
            return null;
        }
    }
}

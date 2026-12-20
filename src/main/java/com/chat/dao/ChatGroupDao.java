package com.chat.dao;

import com.chat.db.Store;
import com.chat.entity.ChatGroup;
import com.chat.entity.User;
import com.chat.util.*;
import java.sql.*;
import java.util.*;
import static com.chat.db.Store.*;

public final class ChatGroupDao {
    public static final int MAX_INVITES = 50;

    public static final class Creation {
        public final long id;
        public final boolean created;
        public final List<String> members;

        Creation(long id, boolean created, Collection<String> members) {
            this.id = id;
            this.created = created;
            this.members = List.copyOf(members);
        }
    }

    public long create(String name, String owner, List<String> members) {
        return create(name, owner, members, null).id;
    }

    public Creation create(String rawName, String owner, List<String> requested, String key) {
        String name = Validator.singleLine(rawName, Validator.MAX_GROUP_NAME_LENGTH, "群名称", true);
        if (requested == null || requested.size() > 200 || key != null && key.isBlank()) {
            throw new ValidationException(ErrorCode.INVALID_REQUEST, "请检查邀请名单与创建编号");
        }
        Validator.checkClientMsgId(key);
        Set<String> ids = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String id : requested) ids.add(Validator.requireQqId(id));
        ids.remove(owner);
        if (ids.isEmpty() || ids.size() > MAX_INVITES) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "请选择 1 到 50 位群成员");
        }
        return transaction(c -> {
            MessageDao.guard(c, "create:" + owner);
            Set<String> invited = new TreeSet<>();
            String sql = "SELECT qq_id FROM users WHERE qq_id IN (" +
                    String.join(",", Collections.nCopies(ids.size(), "?")) + ") ORDER BY qq_id FOR SHARE";
            try (PreparedStatement p = prepare(c, sql, ids.toArray()); ResultSet r = p.executeQuery()) {
                while (r.next()) invited.add(r.getString(1));
            }
            if (invited.size() != ids.size()) {
                throw new ValidationException(ErrorCode.VALIDATION_FAILED, "有成员不可用，请更新名单后再试");
            }
            String list = String.join(",", invited);
            invited.add(owner);
            if (key != null) {
                try (PreparedStatement p = prepare(c, "SELECT * FROM group_creation WHERE owner_id=? AND request_key=?",
                        owner, key); ResultSet r = p.executeQuery()) {
                    if (r.next()) {
                        if (!r.getString("request_name").equals(name) || !r.getString("invited").equals(list))
                            throw new ValidationException(ErrorCode.CONFLICT, "建群编号已被使用");
                        long id = r.getLong("group_id");
                        MessageDao.requireMember(c, owner, Long.toString(id));
                        return new Creation(id, false, invited);
                    }
                }
            }
            update(c, "INSERT INTO chat_groups(name,owner_id) VALUES(?,?)", name, owner);
            long id = Long.parseLong(scalar(c, "SELECT LAST_INSERT_ID()"));
            try (PreparedStatement p = prepare(c, "INSERT INTO group_members(group_id,qq_id) VALUES(?,?)")) {
                for (String member : invited) {
                    p.setLong(1, id);
                    p.setString(2, member);
                    p.addBatch();
                }
                p.executeBatch();
            }
            if (Integer.parseInt(scalar(c, "SELECT COUNT(*) FROM group_members WHERE group_id=?", id)) != invited.size())
                throw new SQLException("group membership incomplete");
            if (key != null) update(c, "INSERT INTO group_creation(owner_id,request_key,group_id,request_name,invited) "
                    + "VALUES(?,?,?,?,?)", owner, key, id, name, list);
            return new Creation(id, true, invited);
        });
    }

    /** Status queries are scoped to the requesting owner and current membership. */
    public Long createdGroupId(String me, String key) {
        return read(c -> {
            String id = scalar(c, "SELECT gc.group_id FROM group_creation gc "
                    + "JOIN group_members gm ON gm.qq_id=gc.owner_id AND gm.group_id=gc.group_id "
                    + "WHERE gc.owner_id=? AND gc.request_key=?", me, key);
            return id == null ? null : Long.valueOf(id);
        });
    }

    public List<User> members(String me, String id) {
        String group = MessageDao.peer(id, true);
        return Store.transaction(c -> {
            MessageDao.requireMember(c, me, group);
            List<User> items = new ArrayList<>();
            try (PreparedStatement p = prepare(c, "SELECT u.qq_id,u.nickname,u.avatar_url FROM group_members gm "
                    + "JOIN users u ON u.qq_id=gm.qq_id WHERE gm.group_id=? ORDER BY gm.joined_at,gm.qq_id",
                    Long.parseLong(group)); ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    User user = new User();
                    user.setQqId(r.getString(1));
                    user.setNickname(r.getString(2));
                    user.setAvatarUrl(r.getString(3));
                    items.add(user);
                }
            }
            return items;
        });
    }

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
            throw new com.chat.db.Store.Unavailable(e, false);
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
            throw new com.chat.db.Store.Unavailable(e, false);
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
            throw new com.chat.db.Store.Unavailable(e, false);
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
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }
}

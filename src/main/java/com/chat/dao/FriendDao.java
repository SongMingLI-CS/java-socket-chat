package com.chat.dao;

import com.chat.entity.User;
import com.chat.util.*;
import java.sql.*;
import java.util.*;
import static com.chat.db.Store.*;

public final class FriendDao {
    static String lockPair(Connection c, String me, String other) throws SQLException {
        String id = scalar(c, "SELECT qq_id FROM users WHERE qq_id=? FOR SHARE", Validator.requireQqId(other));
        if (id == null) throw new ValidationException(ErrorCode.NOT_FOUND, "用户不存在");
        if (me.equals(id)) throw new ValidationException(ErrorCode.VALIDATION_FAILED, "请选择其他用户");
        MessageDao.guard(c, "friend:" + (me.compareTo(id) < 0 ? me + ":" + id : id + ":" + me));
        return id;
    }

    /** A current locking read keeps both edges in place until the message or invitation commits. */
    static void requireMutual(Connection c, String me, Collection<String> targets) throws SQLException {
        if (!com.chat.config.ProjectConfig.friendsOnly() || targets.isEmpty()) return;
        List<String> args = new ArrayList<>();
        args.add(me);
        args.addAll(targets);
        String sql = "SELECT f.friend_id FROM friends f JOIN friends b ON b.user_id=f.friend_id "
                + "AND b.friend_id=f.user_id WHERE f.user_id=? AND f.friend_id IN ("
                + String.join(",", Collections.nCopies(targets.size(), "?")) + ") ORDER BY f.friend_id FOR SHARE";
        int count = 0;
        try (PreparedStatement p = prepare(c, sql, args.toArray()); ResultSet r = p.executeQuery()) {
            while (r.next()) count++;
        }
        if (count != targets.size()) throw new ValidationException(ErrorCode.FRIEND_REQUIRED,
                "请先互加好友，再发送私信或邀请入群");
    }

    public boolean isFriend(String me, String peer) {
        return read(c -> scalar(c, "SELECT 1 FROM friends WHERE user_id=? AND friend_id=?", me, peer) != null);
    }

    static boolean addPair(Connection c, String a, String b) throws SQLException {
        int count = Integer.parseInt(scalar(c, "SELECT COUNT(*) FROM friends WHERE "
                + "(user_id=? AND friend_id=?) OR (user_id=? AND friend_id=?)", a, b, b, a));
        if (count == 2) return false;
        update(c, "INSERT INTO friends(user_id,friend_id) VALUES(?,?),(?,?) "
                + "ON DUPLICATE KEY UPDATE friend_id=friend_id", a, b, b, a);
        return true;
    }

    public boolean addFriendship(String me, String other) {
        return transaction(c -> addPair(c, me, lockPair(c, me, other)));
    }

    public boolean removeFriendship(String me, String other) {
        return transaction(c -> {
            String id = lockPair(c, me, other);
            return update(c, "DELETE FROM friends WHERE (user_id=? AND friend_id=?) "
                    + "OR (user_id=? AND friend_id=?)", me, id, id, me) > 0;
        });
    }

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
            throw new com.chat.db.Store.Unavailable(e, false);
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
        return read(c -> profiles(c, userId));
    }

    public static final class Snapshot {
        public final List<User> profiles;
        public final Map<String, Integer> unread;
        public final int pending;
        public final long unreadTotal;
        Snapshot(List<User> profiles, MessageDao.Unread counts, int pending) {
            this.profiles = List.copyOf(profiles);
            this.unread = Map.copyOf(counts.bySender);
            this.pending = pending;
            this.unreadTotal = counts.total;
        }
    }

    /** All three SELECTs see the same committed state. Presence is supplied separately. */
    public Snapshot snapshot(String me) {
        return transaction(c -> new Snapshot(profiles(c, me), MessageDao.unread(c, me),
                Integer.parseInt(scalar(c, "SELECT COUNT(*) FROM friend_requests WHERE to_id=? AND status=0", me))));
    }

    /** Only resolve relationships for this page of at most 100 search results. */
    public Set<String> knownAmong(String me, List<User> page) {
        if (page.isEmpty()) return Set.of();
        List<String> ids = new ArrayList<>();
        ids.add(me);
        for (User user : page) ids.add(user.getQqId());
        String sql = "SELECT friend_id FROM friends WHERE user_id=? AND friend_id IN ("
                + String.join(",", Collections.nCopies(page.size(), "?")) + ")";
        return read(c -> {
            Set<String> known = new HashSet<>();
            try (PreparedStatement p = prepare(c, sql, ids.toArray()); ResultSet rows = p.executeQuery()) {
                while (rows.next()) known.add(rows.getString(1));
            }
            return known;
        });
    }

    private List<User> profiles(Connection conn, String userId) throws SQLException {
        List<User> list = new ArrayList<>();
        String sql = "SELECT u.qq_id, u.nickname, u.avatar_url, u.signature, u.status "
                + "FROM friends f JOIN users u ON f.friend_id = u.qq_id "
                + "JOIN friends b ON b.user_id=f.friend_id AND b.friend_id=f.user_id "
                + "WHERE f.user_id = ? ORDER BY u.nickname,u.qq_id";
        try (PreparedStatement ps = prepare(conn, sql, userId); ResultSet rs = ps.executeQuery()) {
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
        return list;
    }
}

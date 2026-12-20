package com.chat.dao;

import com.chat.entity.FriendRequest;
import com.chat.util.*;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;
import static com.chat.db.Store.*;

public final class FriendRequestDao {
    private static final int MAX_LIST_SIZE = 200;

    public long create(FriendRequest request) {
        String from = request.getFromId();
        String note = Validator.singleLine(request.getNote(), 120, "好友验证信息", false);
        long result = transaction(c -> {
            String to = FriendDao.lockPair(c, from, request.getToId());
            request.setToId(to);
            if (scalar(c, "SELECT 1 FROM friends WHERE user_id=? AND friend_id=?", from, to) != null)
                throw new ValidationException(ErrorCode.CONFLICT, "你们已经是好友");
            if (scalar(c, "SELECT 1 FROM friend_requests WHERE status=0 AND "
                    + "((from_id=? AND to_id=?) OR (from_id=? AND to_id=?)) LIMIT 1", from, to, to, from) != null)
                throw new ValidationException(ErrorCode.CONFLICT, "已存在待处理的申请，请查看新的朋友");
            update(c, "INSERT INTO friend_requests(from_id,to_id,note) VALUES(?,?,?)", from, to, note);
            return Long.parseLong(scalar(c, "SELECT LAST_INSERT_ID()"));
        });
        request.setId(result);
        return result;
    }

    public static final class Decision {
        public final String peer;
        public final boolean changed;
        public final boolean friends;
        Decision(String peer, boolean changed, boolean friends) {
            this.peer = peer;
            this.changed = changed;
            this.friends = friends;
        }
    }

    public Decision decide(long id, String me, boolean accept) {
        String from = read(c -> scalar(c, "SELECT from_id FROM friend_requests WHERE id=? AND to_id=?", id, me));
        if (from == null) throw new ValidationException(ErrorCode.FORBIDDEN, "无法处理该申请");
        int status = accept ? FriendRequest.STATUS_ACCEPTED : FriendRequest.STATUS_REJECTED;
        return transaction(c -> {
            FriendDao.lockPair(c, me, from);
            String current = scalar(c, "SELECT status FROM friend_requests WHERE id=? AND to_id=? AND from_id=? FOR UPDATE",
                    id, me, from);
            if (current == null) throw new ValidationException(ErrorCode.NOT_FOUND, "申请已失效");
            if (Integer.parseInt(current) != FriendRequest.STATUS_PENDING) {
                if (Integer.parseInt(current) != status)
                    throw new ValidationException(ErrorCode.CONFLICT, "该申请已有处理结果");
                return new Decision(from, false, scalar(c, "SELECT 1 FROM friends WHERE user_id=? AND friend_id=?",
                        me, from) != null);
            }
            if (update(c, "UPDATE friend_requests SET status=?,updated_at=NOW() WHERE id=? AND to_id=? AND status=0",
                    status, id, me) != 1) throw new SQLException("request changed");
            if (accept) FriendDao.addPair(c, me, from);
            return new Decision(from, true, accept);
        });
    }

    public boolean updateStatus(long id, String me, int status) {
        if (status != FriendRequest.STATUS_ACCEPTED && status != FriendRequest.STATUS_REJECTED) return false;
        try { return decide(id, me, status == FriendRequest.STATUS_ACCEPTED).changed; }
        catch (ValidationException unavailable) { return false; }
    }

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
            throw new com.chat.db.Store.Unavailable(e, false);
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
        String sql = "SELECT r.id, r.from_id, r.to_id, r.status, r.created_at, r.updated_at, r.note, "
                + "       u.nickname AS from_nickname "
                + "FROM friend_requests r JOIN users u ON u.qq_id = r.from_id "
                + "WHERE r.to_id = ? " + (onlyPending ? "AND r.status = 0 " : "")
                + "ORDER BY (r.status=0) DESC,r.id DESC LIMIT ?";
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
            throw new com.chat.db.Store.Unavailable(e, false);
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
        String sql = "SELECT r.id, r.from_id, r.to_id, r.status, r.created_at, r.updated_at, r.note, "
                + "       u.nickname AS to_nickname "
                + "FROM friend_requests r JOIN users u ON u.qq_id = r.to_id "
                + "WHERE r.from_id = ? ORDER BY (r.status=0) DESC,r.id DESC LIMIT ?";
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
            throw new com.chat.db.Store.Unavailable(e, false);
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
        String sql = "SELECT id, from_id, to_id, status, created_at, updated_at, note "
                + "FROM friend_requests WHERE id = ?";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRow(rs, false, false) : null;
            }
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
        }
    }

    public int countPending(String userId) {
        String sql = "SELECT COUNT(*) AS c FROM friend_requests WHERE to_id = ? AND status = 0";
        try (Connection conn = DBUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt("c") : 0;
            }
        } catch (SQLException e) {
            throw new com.chat.db.Store.Unavailable(e, false);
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
        request.setNote(rs.getString("note"));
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

package com.chat.dao;

import com.chat.entity.User;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

import static com.chat.db.Store.*;

/** Membership changes share the message allocation guard. A revision binds an action to the roster seen. */
public final class MembershipDao {
    public static final class Roster {
        public final String owner;
        public final long revision;
        public final long membershipId;
        public final List<User> members;

        Roster(String owner, long revision, long membershipId, List<User> members) {
            this.owner = owner;
            this.revision = revision;
            this.membershipId = membershipId;
            this.members = List.copyOf(members);
        }
    }

    public static final class Change {
        public final long revision;
        public final boolean replayed;
        public final List<String> notify;

        Change(long revision, boolean replayed, Collection<String> notify) {
            this.revision = revision;
            this.replayed = replayed;
            this.notify = List.copyOf(notify);
        }
    }

    private static long revision(Connection c, long id) throws SQLException {
        return Long.parseLong(scalar(c, "SELECT COALESCE(MAX(change_id),0) FROM group_changes WHERE group_id=?", id));
    }

    static List<String> ids(Connection c, long id) throws SQLException {
        List<String> result = new ArrayList<>();
        try (PreparedStatement q = prepare(c, "SELECT qq_id FROM group_members WHERE group_id=? ORDER BY qq_id", id);
             ResultSet r = q.executeQuery()) {
            while (r.next()) result.add(r.getString(1));
        }
        return result;
    }

    public Roster roster(String me, String rawId) {
        String group = MessageDao.peer(rawId, true);
        long id = Long.parseLong(group);
        return transaction(c -> {
            MessageDao.requireMember(c, me, group);
            String owner = scalar(c, "SELECT owner_id FROM chat_groups WHERE group_id=?", id);
            String membership = scalar(c, "SELECT membership_id FROM group_members WHERE group_id=? AND qq_id=?", id, me);
            List<User> people = new ArrayList<>();
            try (PreparedStatement q = prepare(c, "SELECT u.qq_id,u.nickname,u.avatar_url FROM group_members m "
                    + "JOIN users u ON u.qq_id=m.qq_id WHERE m.group_id=? "
                    + "ORDER BY (m.qq_id=?) DESC,m.joined_at,m.qq_id", id, owner); ResultSet r = q.executeQuery()) {
                while (r.next()) {
                    User u = new User();
                    u.setQqId(r.getString(1));
                    u.setNickname(r.getString(2));
                    u.setAvatarUrl(r.getString(3));
                    people.add(u);
                }
            }
            return new Roster(owner, revision(c, id), Long.parseLong(membership), people);
        });
    }

    public Change change(String me, String rawId, String action, String rawTarget, long expected, String key) {
        String group = MessageDao.peer(rawId, true);
        long id = Long.parseLong(group);
        String requested = Validator.requireQqId(rawTarget);
        Validator.checkClientMsgId(key);
        if (key == null || key.isBlank() || expected < 0 || action == null
                || !Set.of("invite", "remove", "leave").contains(action))
            throw new ValidationException(ErrorCode.INVALID_REQUEST, "请重新打开群成员列表");
        byte[] requestKey = key.getBytes(StandardCharsets.UTF_8);
        return transaction(c -> {
            MessageDao.guard(c, "change:" + me);
            MessageDao.guard(c, "g:" + group);
            // Replays can only confirm this actor's own historical result, never disclose current members.
            try (PreparedStatement q = prepare(c, "SELECT * FROM group_changes WHERE actor_id=? AND request_key=?",
                    me, requestKey); ResultSet r = q.executeQuery()) {
                if (r.next()) {
                    if (r.getLong("group_id") != id || !action.equals(r.getString("action"))
                            || !requested.equalsIgnoreCase(r.getString("target_id"))
                            || r.getLong("prior_revision") != expected)
                        throw new ValidationException(ErrorCode.CONFLICT, "成员操作编号已使用");
                    return new Change(r.getLong("change_id"), true, List.of());
                }
            }
            MessageDao.requireMember(c, me, group);
            String owner = scalar(c, "SELECT owner_id FROM chat_groups WHERE group_id=?", id);
            boolean leaving = "leave".equals(action);
            if (leaving ? me.equals(owner) || !me.equalsIgnoreCase(requested) : !me.equals(owner))
                throw new ValidationException(ErrorCode.FORBIDDEN, leaving ? "只能由普通成员本人退出" : "只有群主可管理成员");
            if (owner.equalsIgnoreCase(requested))
                throw new ValidationException(ErrorCode.FORBIDDEN, "不能移除或重复邀请群主");
            if (revision(c, id) != expected)
                throw new ValidationException(ErrorCode.CONFLICT, "成员名单已变更，请刷新后再操作");
            String target = scalar(c, "SELECT qq_id FROM users WHERE qq_id=? FOR SHARE", requested);
            if (target == null) throw new ValidationException(ErrorCode.NOT_FOUND, "找不到该用户");
            List<String> recipients = ids(c, id);
            boolean adding = "invite".equals(action);
            if (recipients.contains(target) == adding)
                throw new ValidationException(ErrorCode.CONFLICT, adding ? "已经在群里了" : "对方已经不在群里");
            if (adding) {
                if (recipients.size() >= ChatGroupDao.MAX_INVITES + 1)
                    throw new ValidationException(ErrorCode.CONFLICT, "群成员已满");
                FriendDao.requireMutual(c, me, List.of(target));
                recipients.add(target);
            }
            // First consistent read follows the group guard, including the last committed send.
            long boundary = Long.parseLong(scalar(c, "SELECT GREATEST("
                    + "COALESCE((SELECT MAX(msg_id) FROM messages WHERE msg_type='GROUP_CHAT' AND to_id=?),0),"
                    + "COALESCE((SELECT MAX(msg_id) FROM messages_archive WHERE msg_type='GROUP_CHAT' AND to_id=?),0))",
                    group, group));
            update(c, "INSERT INTO group_changes(group_id,actor_id,request_key,action,target_id,prior_revision,boundary_id) "
                    + "VALUES(?,?,?,?,?,?,?)", id, me, requestKey, action, target, expected, boundary);
            long change = Long.parseLong(scalar(c, "SELECT LAST_INSERT_ID()"));
            update(c, "DELETE FROM group_read WHERE group_id=? AND qq_id=?", id, target);
            update(c, "DELETE FROM conversation_pref WHERE user_id=? AND is_group=1 AND peer_id=?", target, group);
            int changed = adding ? update(c, "INSERT INTO group_members(group_id,qq_id,visible_after_msg_id,membership_id) "
                    + "VALUES(?,?,?,?)", id, target, boundary, change)
                    : update(c, "DELETE FROM group_members WHERE group_id=? AND qq_id=?", id, target);
            if (changed != 1) throw new SQLException("membership action incomplete");
            return new Change(change, false, recipients);
        });
    }

    public String receipt(String me, String key) {
        Validator.requireText(Validator.checkClientMsgId(key), "原操作编号");
        return read(c -> scalar(c, "SELECT change_id FROM group_changes WHERE actor_id=? AND request_key=?",
                me, key.getBytes(StandardCharsets.UTF_8)));
    }
}

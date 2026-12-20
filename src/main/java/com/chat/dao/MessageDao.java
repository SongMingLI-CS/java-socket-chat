package com.chat.dao;

import com.chat.db.Store;
import com.chat.entity.Conversation;
import com.chat.entity.Message;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;

import static com.chat.db.Store.*;

/** Message IDs order commits within one conversation, not across conversations. */
public final class MessageDao {
    public static final int MAX_PAGE_SIZE = 100;
    public static final int DEFAULT_PAGE_SIZE = 30;
    private static final String FIELDS = "msg_id,from_id,to_id,content,client_msg_id,msg_type,send_time,is_read";
    private static final String ONLY_COLD =
            " AND NOT EXISTS (SELECT 1 FROM messages hot WHERE hot.msg_id=m.msg_id)";
    // An archived ID below the smallest hot ID cannot overlap. Do not assume the rest
    // are disjoint: a restore can interleave IDs and a partial copy can duplicate them.
    private static final String SUMMARY_COLD =
            " AND (m.msg_id < COALESCE((SELECT MIN(msg_id) FROM messages),9223372036854775807)"
            + " OR NOT EXISTS (SELECT 1 FROM messages hot WHERE hot.msg_id=m.msg_id))";

    public static final class Receipt {
        public final Message message;
        public final boolean created;
        public final List<String> recipients;

        Receipt(Message message, boolean created, List<String> recipients) {
            this.message = message;
            this.created = created;
            this.recipients = List.copyOf(recipients);
        }
    }

    public static final class Page {
        public final List<Message> items;
        public final boolean more;
        public final long firstUnread;

        Page(List<Message> items, boolean more, long firstUnread) {
            this.firstUnread = firstUnread;
            this.items = List.copyOf(items);
            this.more = more;
        }
    }

    public static String peer(String value, boolean group) {
        String id = Validator.requireQqId(value);
        if (group) {
            try {
                long n = Long.parseLong(id);
                if (n <= 0 || !Long.toString(n).equals(id)) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                throw new ValidationException(ErrorCode.VALIDATION_FAILED, "群号格式不正确");
            }
        }
        return id;
    }

    static long requireMember(Connection c, String me, String group) throws SQLException {
        String floor = scalar(c, "SELECT visible_after_msg_id FROM group_members WHERE group_id=? AND qq_id=? FOR SHARE",
                Long.parseLong(group), me);
        if (floor == null || Long.parseLong(floor) < 0) {
            throw new ValidationException(ErrorCode.FORBIDDEN, "没有该群的访问权限");
        }
        return Long.parseLong(floor);
    }

    private static void requireVisible(long id, long floor) {
        if (id <= floor) throw new ValidationException(ErrorCode.FORBIDDEN, "该消息不在本次入群范围内");
    }

    static void guard(Connection c, String key) throws SQLException {
        update(c, "INSERT INTO conversation_guard(conversation_key) VALUES(?) "
                + "ON DUPLICATE KEY UPDATE conversation_key=conversation_key", key);
    }

    /** The sender guard serializes a reused key even if two requests disagree about their destination. */
    public Receipt submit(Message input) {
        String me = Validator.requireQqId(input.getFromId());
        boolean group = input.isGroupMessage();
        String target = peer(input.getToId(), group);
        String key = Validator.checkClientMsgId(input.getClientMsgId());
        String text = Validator.requireMessageContent(input.getContent());
        String type = group ? Message.TYPE_GROUP : Message.TYPE_PRIVATE;
        if (key != null && key.isBlank()) throw new ValidationException(ErrorCode.INVALID_REQUEST, "消息编号不能为空");

        return Store.transaction(c -> {
            String to = target;
            if (!group) {
                to = scalar(c, "SELECT qq_id FROM users WHERE qq_id=? FOR SHARE", target);
                if (to == null) throw new ValidationException(ErrorCode.NOT_FOUND, "接收者不存在");
                if (me.equals(to)) throw new ValidationException(ErrorCode.VALIDATION_FAILED, "不能给自己发送消息");
            }
            // Acquire locks before making a consistent read. The snapshot must include the previous commit.
            guard(c, "send:" + me);
            guard(c, group ? "g:" + to : pair(me, to));
            long floor = group ? requireMember(c, me, to) : 0;
            Message prior = lookup(c, me, key);
            if (prior != null) {
                if (prior.isGroupMessage()) requireVisible(prior.getMsgId(), requireMember(c, me, prior.getToId()));
                if (!to.equals(prior.getToId()) || !type.equals(prior.getMsgType())
                        || !text.equals(prior.getContent())) {
                    throw new ValidationException(ErrorCode.CONFLICT, "该发送编号已用于另一条消息");
                }
                return new Receipt(prior, false, List.of());
            }
            // Old private receipts remain queryable. Only new writes require a current friendship.
            if (!group) FriendDao.requireMutual(c, me, List.of(to));
            LocalDateTime now = LocalDateTime.now().withNano(0);
            update(c, "INSERT INTO messages(from_id,to_id,content,client_msg_id,msg_type,send_time,is_read) "
                    + "VALUES(?,?,?,?,?,?,0)", me, to, text, key, type, Timestamp.valueOf(now));
            long id = Long.parseLong(scalar(c, "SELECT LAST_INSERT_ID()"));
            if (group) requireVisible(id, floor);
            if (key != null) {
                update(c, "INSERT INTO message_request(from_id,client_key,msg_id,msg_type,to_id,saved_at) "
                        + "VALUES(?,?,?,?,?,?)", me, bytes(key), id, type, to, Timestamp.valueOf(now));
            }
            List<String> targets = new ArrayList<>();
            if (group) {
                try (PreparedStatement p = prepare(c, "SELECT qq_id FROM group_members WHERE group_id=? "
                        + "AND qq_id<>? FOR SHARE", Long.parseLong(to), me); ResultSet rows = p.executeQuery()) {
                    while (rows.next()) targets.add(rows.getString(1));
                }
            } else targets.add(to);
            Message stored = new Message(me, to, text);
            stored.setSendTime(now);
            stored.setMsgType(type);
            stored.setClientMsgId(key);
            stored.setMsgId(id);
            return new Receipt(stored, true, targets);
        });
    }

    private static String pair(String a, String b) {
        return "p:" + (a.compareTo(b) < 0 ? a + ":" + b : b + ":" + a);
    }

    public long save(Message input) {
        Message m = submit(input).message;
        input.setMsgId(m.getMsgId());
        input.setSendTime(m.getSendTime());
        return m.getMsgId();
    }

    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    public Message status(String me, String key) {
        return transaction(c -> {
            Message found = lookup(c, me, key);
            if (found != null && found.isGroupMessage())
                requireVisible(found.getMsgId(), requireMember(c, me, found.getToId()));
            return found;
        });
    }

    private Message lookup(Connection c, String me, String key) throws SQLException {
        if (key == null) return null;
        String id = scalar(c, "SELECT msg_id FROM message_request WHERE from_id=? AND client_key=?", me, bytes(key));
        if (id == null) return null;
        String sql = "SELECT " + FIELDS + " FROM messages WHERE msg_id=? AND from_id=? UNION ALL SELECT "
                + FIELDS + " FROM messages_archive WHERE msg_id=? AND from_id=? LIMIT 1";
        try (PreparedStatement p = prepare(c, sql, id, me, id, me); ResultSet rows = p.executeQuery()) {
            if (!rows.next() || !key.equals(rows.getString("client_msg_id"))) {
                throw new SQLException("inconsistent message receipt", "23000");
            }
            return map(rows);
        }
    }

    public List<Message> findHistory(String me, String target, Long before, int limit) {
        return page(me, target, false, before, null, limit).items;
    }

    public Page page(String me, String target, boolean group, Long before, Long after, int limit) {
        if (before != null && after != null || before != null && before <= 0 || after != null && after < 0) {
            throw new ValidationException(ErrorCode.VALIDATION_FAILED, "翻页位置无效");
        }
        String to = peer(target, group);
        int size = limit <= 0 ? DEFAULT_PAGE_SIZE : Math.min(limit, MAX_PAGE_SIZE);
        return transaction(c -> {
            long floor = group ? requireMember(c, me, to) : 0;
            String scope = group
                    ? "m.msg_type='GROUP_CHAT' AND m.to_id=? AND m.msg_id>?"
                    : "m.msg_type='PRIVATE_CHAT' AND ((m.from_id=? AND m.to_id=?) OR (m.from_id=? AND m.to_id=?))";
            String range = after != null ? " AND m.msg_id>?" : before != null ? " AND m.msg_id<?" : "";
            String order = " ORDER BY msg_id " + (after != null ? "ASC" : "DESC") + " LIMIT " + (size + 1);
            String sql = "(SELECT " + FIELDS + " FROM messages m WHERE " + scope + range + order
                    + ") UNION ALL (SELECT " + FIELDS + " FROM messages_archive m WHERE "
                    + scope + range + ONLY_COLD + order + ")" + order;
            List<Object> args = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                if (group) Collections.addAll(args, to, floor);
                else Collections.addAll(args, me, to, to, me);
                if (!range.isEmpty()) args.add(after == null ? before : after);
            }
            List<Message> messages = new ArrayList<>();
            try (PreparedStatement p = prepare(c, sql, args.toArray()); ResultSet rows = p.executeQuery()) {
                while (rows.next()) messages.add(map(rows));
            }
            boolean more = messages.size() > size;
            if (more) messages.remove(size);
            if (after == null) Collections.reverse(messages);
            // Read the anchor in the same snapshot. A stale/missing conversation list must
            // never let a freshly opened room skip the older part of its unread range.
            long firstUnread = 0;
            if (before == null && after == null && more) {
                String first = scalar(c, "SELECT MIN(first_id) FROM (" + firstUnseen("messages",group,false)
                        + " UNION ALL " + firstUnseen("messages_archive",group,true) + ") anchors",
                        group ? new Object[]{Long.parseLong(to),me,to,me,Long.parseLong(to),me,to,me}
                              : new Object[]{me,to,me,to});
                if (first != null) firstUnread = Long.parseLong(first);
            }
            return new Page(messages, more, firstUnread);
        });
    }

    private static String firstUnseen(String table, boolean group, boolean cold) {
        String query = "SELECT MIN(m.msg_id) AS first_id FROM " + table + " m ";
        query += group ? "JOIN group_members gm ON gm.group_id=? AND gm.qq_id=? "
                + "LEFT JOIN group_read gr ON gr.group_id=gm.group_id AND gr.qq_id=gm.qq_id "
                + "WHERE m.msg_type='GROUP_CHAT' AND m.to_id=? AND m.from_id<>? "
                + "AND m.msg_id>GREATEST(gm.visible_after_msg_id,COALESCE(gr.last_msg_id,0))"
                : "WHERE m.msg_type='PRIVATE_CHAT' AND m.to_id=? AND m.from_id=? AND m.is_read=0";
        return query + (cold ? ONLY_COLD : "");
    }

    private static Message map(ResultSet r) throws SQLException {
        Message m = new Message(r.getString("from_id"), r.getString("to_id"), r.getString("content"));
        m.setMsgId(r.getLong("msg_id"));
        m.setClientMsgId(r.getString("client_msg_id"));
        m.setMsgType(r.getString("msg_type"));
        m.setSendTime(r.getTimestamp("send_time").toLocalDateTime());
        m.setRead(r.getBoolean("is_read"));
        return m;
    }

    public int markRead(String me, String target, long id) { return markRead(me, target, false, id); }

    public int markRead(String me, String target, boolean group, long id) {
        String to = peer(target, group);
        return transaction(c -> {
            if (group) requireVisible(id, requireMember(c, me, to));
            String filter = group ? "msg_type='GROUP_CHAT' AND to_id=?"
                    : "msg_type='PRIVATE_CHAT' AND ((from_id=? AND to_id=?) OR (from_id=? AND to_id=?))";
            Object[] args = group ? new Object[]{id, to, id, to}
                    : new Object[]{id, me, to, to, me, id, me, to, to, me};
            if (id <= 0 || scalar(c, "SELECT 1 FROM messages WHERE msg_id=? AND " + filter
                    + " UNION ALL SELECT 1 FROM messages_archive WHERE msg_id=? AND " + filter, args) == null) {
                throw new ValidationException(ErrorCode.VALIDATION_FAILED, "消息位点不属于当前会话");
            }
            if (group) {
                update(c, "INSERT INTO group_read(group_id,qq_id,last_msg_id) VALUES(?,?,0) "
                        + "ON DUPLICATE KEY UPDATE last_msg_id=last_msg_id", Long.parseLong(to), me);
                return update(c, "UPDATE group_read SET last_msg_id=? WHERE group_id=? AND qq_id=? "
                        + "AND last_msg_id<?", id, Long.parseLong(to), me, id);
            }
            String filterUnread = " SET is_read=1 WHERE msg_type='PRIVATE_CHAT' "
                    + "AND to_id=? AND from_id=? AND is_read=0 AND msg_id<=?";
            int changed = update(c, "UPDATE messages" + filterUnread, me, to, id);
            // Older installations may have moved unread messages. New archiving never does.
            if (scalar(c, "SELECT 1 FROM messages_archive WHERE to_id=? AND from_id=? AND msg_id<=? "
                    + "AND is_read=0 AND msg_type='PRIVATE_CHAT' LIMIT 1", me, to, id) != null) {
                changed += update(c, "UPDATE messages_archive" + filterUnread, me, to, id);
            }
            return changed;
        });
    }

    static final class Unread {
        final Map<String,Integer> bySender = new HashMap<>();
        long total;
    }

    // Keep per-contact counts even for muted conversations. Global badges use the visible scope.
    private static String unseen(String table, boolean cold) {
        String extra = cold ? SUMMARY_COLD : "";
        // A nearly caught-up hot group can use the receiver/cursor path. Forcing the
        // covering index on this branch made MySQL read every already-seen group row.
        String roomHint = cold ? " FORCE INDEX(idx_inbox)" : " IGNORE INDEX(idx_inbox,idx_outbox)";
        return "SELECT 0 AS grp,m.from_id AS peer,COUNT(*) AS pending_count FROM " + table
                + " m FORCE INDEX(idx_inbox) WHERE m.to_id=? AND m.is_read=0 AND m.msg_type='PRIVATE_CHAT'"
                + extra + " GROUP BY m.from_id"
                + " UNION ALL SELECT 1,m.to_id,COUNT(*) FROM group_members gm JOIN " + table + " m" + roomHint
                + " ON m.msg_type='GROUP_CHAT' AND m.to_id=CAST(gm.group_id AS CHAR CHARACTER SET utf8mb4) "
                + "COLLATE utf8mb4_unicode_ci LEFT JOIN group_read gr ON gr.group_id=gm.group_id "
                + "AND gr.qq_id=gm.qq_id WHERE gm.qq_id=? AND m.from_id<>? "
                + "AND m.msg_id>GREATEST(gm.visible_after_msg_id,COALESCE(gr.last_msg_id,0))"
                + extra + " GROUP BY m.to_id";
    }

    static Unread unread(Connection c, String me) throws SQLException {
        String sql = "WITH pending AS (" + unseen("messages",false) + " UNION ALL "
                + unseen("messages_archive",true) + "), counts AS (SELECT grp,peer,SUM(pending_count) AS n "
                + "FROM pending GROUP BY grp,peer) SELECT s.*,p.hidden,p.muted FROM counts s "
                + "LEFT JOIN conversation_pref p ON p.user_id=? AND p.is_group=s.grp AND p.peer_id=s.peer";
        Unread result = new Unread();
        try (PreparedStatement p = prepare(c, sql, me,me,me,me,me,me,me); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                if (!r.getBoolean("grp")) result.bySender.put(r.getString("peer"), r.getInt("n"));
                if (!r.getBoolean("hidden") && !r.getBoolean("muted")) result.total += r.getLong("n");
            }
        }
        return result;
    }

    public Map<String, Integer> unreadBySender(String me) {
        return read(c -> unread(c, me).bySender);
    }

    public int countUnread(String me, String peer) { return unreadBySender(me).getOrDefault(peer, 0); }

    public int countUnreadTotal(String me) {
        return read(c -> Math.toIntExact(unread(c, me).total));
    }

    // Restrict rows before aggregation. Carry only one summary per peer and direction.
    // The group tail includes the user's own messages, the unread count does not.
    private static String visible(String table, boolean cold) {
        String extra = cold ? SUMMARY_COLD : "";
        String unread = "m.from_id<>? AND m.msg_id>COALESCE(gr.last_msg_id,0)";
        return "SELECT 0 AS grp,m.to_id AS peer,0 AS membership_id,MAX(m.msg_id) AS last_id,"
                + "0 AS unread,NULL AS first_unread FROM " + table + " m FORCE INDEX(idx_outbox) "
                + "WHERE m.msg_type='PRIVATE_CHAT' AND m.from_id=? AND m.to_id<>?" + extra + " GROUP BY m.to_id"
                + " UNION ALL SELECT 0,m.from_id,0,MAX(m.msg_id),SUM(m.is_read=0),MIN(IF(m.is_read=0,m.msg_id,NULL)) "
                + "FROM " + table + " m FORCE INDEX(idx_inbox) WHERE m.msg_type='PRIVATE_CHAT' AND m.to_id=?"
                + extra + " GROUP BY m.from_id"
                + " UNION ALL SELECT 1,m.to_id,gm.membership_id,MAX(m.msg_id),SUM(" + unread + "),"
                + "MIN(IF(" + unread + ",m.msg_id,NULL)) FROM group_members gm "
                + "LEFT JOIN group_read gr ON gr.group_id=gm.group_id AND gr.qq_id=gm.qq_id "
                + "JOIN " + table + " m FORCE INDEX(idx_inbox) ON m.msg_type='GROUP_CHAT' "
                + "AND m.to_id=CAST(gm.group_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci "
                + "WHERE gm.qq_id=? AND m.msg_id>gm.visible_after_msg_id" + extra
                + " GROUP BY m.to_id,gm.membership_id";
    }

    public List<Conversation> findConversations(String me) {
        String sql = "WITH visible AS (" + visible("messages", false) + " UNION ALL "
                + visible("messages_archive", true) + "), summaries AS (SELECT grp,peer,MAX(membership_id) AS membership_id,"
                + "MAX(last_id) AS last_id,SUM(unread) AS unread,MIN(first_unread) AS first_unread "
                + "FROM visible WHERE last_id IS NOT NULL GROUP BY grp,peer) "
                + "SELECT s.*,COALESCE(h.from_id,a.from_id) AS author,COALESCE(h.content,a.content) AS body,"
                + "COALESCE(h.send_time,a.send_time) AS sent,COALESCE(u.nickname,g.name,s.peer) AS title,"
                + "u.avatar_url,p.pinned,p.hidden,p.muted,au.nickname AS author_name FROM summaries s "
                + "LEFT JOIN messages h ON h.msg_id=s.last_id LEFT JOIN messages_archive a ON a.msg_id=s.last_id "
                + "LEFT JOIN users u ON s.grp=0 AND u.qq_id=s.peer LEFT JOIN chat_groups g ON s.grp=1 "
                + "AND CAST(g.group_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci=s.peer "
                + "LEFT JOIN users au ON au.qq_id=COALESCE(h.from_id,a.from_id) "
                + "LEFT JOIN conversation_pref p ON p.user_id=? AND p.is_group=s.grp AND p.peer_id=s.peer "
                + "ORDER BY COALESCE(p.pinned,0) DESC,s.last_id DESC";
        return read(c -> {
            List<Conversation> result = new ArrayList<>();
            try (PreparedStatement p = prepare(c, sql, Collections.nCopies(13, me).toArray());
                 ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    Conversation v = new Conversation();
                    v.setPeerId(r.getString("peer"));
                    v.setPeerName(r.getString("title"));
                    v.setAvatarUrl(r.getString("avatar_url"));
                    v.setGroup(r.getBoolean("grp"));
                    v.setMembershipId(r.getLong("membership_id"));
                    v.setLastMsgId(r.getLong("last_id"));
                    v.setLastFromMe(me.equals(r.getString("author")));
                    v.setLastAuthor(r.getString("author_name"));
                    v.setLastContent(r.getString("body"));
                    v.setLastTime(r.getTimestamp("sent").toLocalDateTime());
                    v.setUnreadCount(r.getInt("unread"));
                    v.setFirstUnreadId(r.getLong("first_unread"));
                    v.setPinned(r.getBoolean("pinned"));
                    v.setHidden(r.getBoolean("hidden"));
                    v.setMuted(r.getBoolean("muted"));
                    result.add(v);
                }
            }
            return result;
        });
    }

    public long countAll() { return read(c -> Long.parseLong(scalar(c, "SELECT COUNT(*) FROM messages"))); }

    /** Lock exact eligible IDs. Conflicting copies abort the entire batch and keep the hot rows. */
    public int archiveReadMessages(LocalDateTime olderThan, int batchLimit) {
        int limit = Math.max(1, Math.min(batchLimit, 5000));
        return transaction(c -> {
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement p = prepare(c, "SELECT msg_id FROM messages WHERE is_read=1 "
                    + "AND msg_type='PRIVATE_CHAT' AND send_time<? ORDER BY msg_id LIMIT ? FOR UPDATE",
                    Timestamp.valueOf(olderThan), limit); ResultSet r = p.executeQuery()) {
                while (r.next()) ids.add(r.getLong(1));
            }
            if (ids.isEmpty()) return 0;
            String selection = "m.msg_id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
            update(c, "INSERT INTO messages_archive(" + FIELDS + ") SELECT " + FIELDS + " FROM messages m WHERE "
                    + selection + " ON DUPLICATE KEY UPDATE msg_id=messages_archive.msg_id", ids.toArray());
            String matching = "a.msg_id=m.msg_id AND BINARY a.from_id=BINARY m.from_id "
                    + "AND BINARY a.to_id=BINARY m.to_id AND BINARY a.content=BINARY m.content "
                    + "AND (BINARY a.client_msg_id <=> BINARY m.client_msg_id) AND BINARY a.msg_type=BINARY m.msg_type "
                    + "AND a.send_time=m.send_time AND a.is_read=m.is_read";
            int removed = update(c, "DELETE m FROM messages m JOIN messages_archive a ON " + matching
                    + " WHERE " + selection, ids.toArray());
            if (removed != ids.size()) throw new SQLException("archive reconciliation failed", "23000");
            return removed;
        });
    }
}

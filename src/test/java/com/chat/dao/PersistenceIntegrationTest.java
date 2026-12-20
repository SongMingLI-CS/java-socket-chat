package com.chat.dao;

import com.chat.db.SchemaMigrator;
import com.chat.entity.ChatGroup;
import com.chat.entity.Conversation;
import com.chat.entity.ConversationState;
import com.chat.entity.FriendRequest;
import com.chat.entity.Message;
import com.chat.entity.User;
import com.chat.entity.UserToken;
import com.chat.util.DBUtil;
import com.chat.util.PasswordUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据持久化集成测试（连真实 MySQL）。
 *
 * <p><b>为什么必须连真实数据库？</b>本项目的核心问题正是「页面能打开，但数据
 * 没有真正落库」。用内存假实现（H2 / Mockito）测 DAO 只能验证「SQL 拼对了」，
 * 无法验证 MySQL 真实行为——例如唯一键冲突语义、
 * {@code ON DUPLICATE KEY UPDATE} 的返回值、分区表写入、外键级联等
 * 都是 MySQL 特有的。</p>
 *
 * <p><b>安全隔离：</b>测试通过 surefire 的 {@code chat.db.url} 指向独立库
 * {@code chat_system_test}（见 pom.xml），因此<b>绝不会</b>触碰业务库
 * {@code chat_system}。首次运行会由 {@link SchemaMigrator} 自动建库建表。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CHAT_RUN_DATABASE_TESTS", matches = "true")
class PersistenceIntegrationTest {

    /** 本次测试运行的唯一前缀，避免重复执行相互干扰。 */
    private static final String RUN = "t" + (System.currentTimeMillis() % 1000000);

    private static String userA;
    private static String userB;

    @BeforeAll
    static void prepareSchema() throws SQLException {
        // 自动建库 + 应用全部迁移，同时验证迁移器在全新库上能跑通
        com.chat.db.TestDatabase.requireDisposable();
        SchemaMigrator.bootstrapAndMigrate();
        assertTrue(SchemaMigrator.currentVersion() >= 10,
                "迁移后版本应至少为 V10，实际: V" + SchemaMigrator.currentVersion());

        userA = RUN + "a";
        userB = RUN + "b";
        UserDao userDao = new UserDao();
        userDao.save(newUser(userA, "用户A"));
        userDao.save(newUser(userB, "用户B"));
        for (String suffix : List.of("h1", "h2", "r1", "r2", "c1", "c2", "c3", "ar1", "ar2", "s1", "s2")) {
            User fixture = new User();
            fixture.setQqId(RUN + suffix);
            fixture.setNickname(suffix);
            fixture.setPassword("disabled");
            assertTrue(userDao.save(fixture));
        }
        FriendDao friends = new FriendDao();
        friends.addFriendship(userA,userB);
        for (String pair : List.of("h1:h2","r1:r2","c1:c2","c1:c3","ar1:ar2")) {
            String[] ids = pair.split(":");
            friends.addFriendship(RUN + ids[0], RUN + ids[1]);
        }
    }

    private static User newUser(String qqId, String nickname) {
        User user = new User();
        user.setQqId(qqId);
        user.setNickname(nickname);
        user.setPassword(PasswordUtil.hash("pw123456"));
        user.setStatus(User.STATUS_OFFLINE);
        return user;
    }

    /* ==================== UserDao ==================== */

    @Test
    @DisplayName("用户写入后可读回，哈希列与其它字段完整")
    void userCrud() {
        UserDao dao = new UserDao();
        User loaded = dao.findByQqId(userA);
        assertNotNull(loaded);
        assertEquals("用户A", loaded.getNickname());
        assertTrue(PasswordUtil.verify("pw123456", loaded.getPassword()));
        assertNotNull(loaded.getCreatedAt(), "createdAt 应由数据库默认值填充");

        assertTrue(dao.exists(userA));
        assertFalse(dao.exists(RUN + "does-not-exist"));
        assertNull(dao.findByQqId(RUN + "ghost"));
    }

    @Test
    @DisplayName("在线状态可写回，且 resetAllStatusToOffline 生效")
    void userStatusLifecycle() {
        UserDao dao = new UserDao();
        assertTrue(dao.updateStatus(userA, User.STATUS_ONLINE));
        assertEquals(User.STATUS_ONLINE, dao.findByQqId(userA).getStatus());

        dao.resetAllStatusToOffline();
        assertEquals(User.STATUS_OFFLINE, dao.findByQqId(userA).getStatus(),
                "重置后不应残留在线状态");
    }

    @Test
    @DisplayName("资料更新只改指定字段，且不影响口令列")
    void userProfileUpdate() {
        UserDao dao = new UserDao();
        String beforeHash = dao.findByQqId(userB).getPassword();
        assertTrue(dao.updateProfile(userB, "用户B改", "新签名", null));
        User updated = dao.findByQqId(userB);
        assertEquals("用户B改", updated.getNickname());
        assertEquals("新签名", updated.getSignature());
        assertEquals(beforeHash, updated.getPassword(), "改资料不得触碰口令");
    }

    @Test
    @DisplayName("服务端用户检索：按昵称与 QQ 号匹配，且 limit 生效")
    void userSearch() {
        UserDao dao = new UserDao();
        List<User> byName = dao.search("用户A", 10);
        assertTrue(byName.stream().anyMatch(u -> userA.equals(u.getQqId())));

        List<User> byId = dao.search(RUN, 100);
        assertTrue(byId.size() >= 2, "应能按 QQ 前缀同时命中测试用户");

        assertEquals(1, dao.search(RUN, 1).size(), "limit 必须生效");
        assertTrue(dao.search("绝对不存在的昵称zzz", 10).isEmpty());
    }

    @Test
    @DisplayName("批量查询用户资料（IN 查询）且不返回口令字段")
    void batchProfiles() {
        UserDao dao = new UserDao();
        List<User> users = dao.findProfilesByIds(Arrays.asList(userA, userB, RUN + "ghost"));
        assertEquals(2, users.size());
        for (User user : users) {
            assertNull(user.getPassword(), "资料查询不得返回口令");
        }
        assertTrue(dao.findProfilesByIds(Collections.emptyList()).isEmpty());
    }

    /* ==================== MessageDao：核心持久化 ==================== */

    @Test
    @DisplayName("消息落库后可读回，并得到自增主键（刷新不丢消息的根本保证）")
    void messageIsPersisted() {
        MessageDao dao = new MessageDao();
        Message message = new Message(userA, userB, "第一条真实落库的消息");
        message.setClientMsgId("cm-" + RUN + "-1");
        long msgId = dao.save(message);

        assertTrue(msgId > 0, "应返回数据库生成的主键");
        Message stored = dao.findHistory(userA, userB, null, 10).stream()
                .filter(m -> msgId == m.getMsgId())
                .findFirst()
                .orElse(null);
        assertNotNull(stored, "落库后必须能按历史查询读回");
        assertEquals("第一条真实落库的消息", stored.getContent());
        assertEquals(userA, stored.getFromId());
        assertFalse(stored.isRead());
    }

    @Test
    @DisplayName("同一 clientMsgId 重复发送不会产生重复记录（幂等）")
    void messageSaveIsIdempotent() {
        MessageDao dao = new MessageDao();
        String clientMsgId = "cm-" + RUN + "-idem";

        Message first = new Message(userA, userB, "重发测试");
        first.setClientMsgId(clientMsgId);
        long firstId = dao.save(first);

        Message second = new Message(userA, userB, "重发测试");
        second.setClientMsgId(clientMsgId);
        long secondId = dao.save(second);

        assertEquals(firstId, secondId, "幂等写入必须返回同一个 msgId");
        long occurrences = dao.findHistory(userA, userB, null, 100).stream()
                .filter(m -> clientMsgId.equals(m.getClientMsgId()))
                .count();
        assertEquals(1, occurrences, "数据库中不应出现重复行");
    }

    @Test
    @DisplayName("历史查询按游标分页，返回升序结果且 limit 被收敛")
    void historyCursorPagination() {
        MessageDao dao = new MessageDao();
        String sender = RUN + "h1";
        String receiver = RUN + "h2";
        for (int i = 1; i <= 12; i++) {
            Message message = new Message(sender, receiver, "分页消息-" + i);
            message.setClientMsgId("cm-" + RUN + "-page-" + i);
            dao.save(message);
        }

        List<Message> latest = dao.findHistory(sender, receiver, null, 5);
        assertEquals(5, latest.size());
        assertEquals("分页消息-12", latest.get(latest.size() - 1).getContent(),
                "升序返回的最后一条应是最新消息");

        long firstId = latest.get(0).getMsgId();
        List<Message> older = dao.findHistory(sender, receiver, firstId, 5);
        assertEquals(5, older.size());
        assertTrue(older.get(older.size() - 1).getMsgId() < firstId, "游标应返回更早的消息");

        // limit 上限收敛（MAX_PAGE_SIZE = 100）
        assertEquals(12, dao.findHistory(sender, receiver, null, 10000).size());
    }

    @Test
    @DisplayName("已读标记与未读计数：markRead 只影响对方发给我的消息")
    void readReceiptAndUnreadCount() {
        MessageDao dao = new MessageDao();
        String sender = RUN + "r1";
        String receiver = RUN + "r2";
        Message message = new Message(sender, receiver, "需要被标记已读");
        message.setClientMsgId("cm-" + RUN + "-read");
        long msgId = dao.save(message);

        assertEquals(1, dao.countUnread(receiver, sender), "接收方应有 1 条未读");
        assertEquals(0, dao.countUnread(sender, receiver), "发送方不应有未读");

        assertEquals(1, dao.markRead(receiver, sender, msgId));
        assertEquals(0, dao.countUnread(receiver, sender));
        assertEquals(0, dao.markRead(receiver, sender, msgId), "重复标记不应再有受影响行");
    }

    @Test
    @DisplayName("会话聚合：每个对端一条，带最后消息与未读数")
    void conversationAggregation() {
        MessageDao dao = new MessageDao();
        String me = RUN + "c1";
        String p1 = RUN + "c2";
        String p2 = RUN + "c3";

        Message m1 = new Message(me, p1, "我给 p1 的消息");
        m1.setClientMsgId("cm-" + RUN + "-conv-1");
        dao.save(m1);

        Message m2 = new Message(p2, me, "p2 给我的消息 1");
        m2.setClientMsgId("cm-" + RUN + "-conv-2");
        dao.save(m2);
        Message m3 = new Message(p2, me, "p2 给我的消息 2");
        m3.setClientMsgId("cm-" + RUN + "-conv-3");
        dao.save(m3);

        java.util.Map<String, Conversation> byPeer = new HashMap<>();
        for (Conversation conversation : dao.findConversations(me)) {
            byPeer.put(conversation.getPeerId(), conversation);
        }

        assertTrue(byPeer.containsKey(p1), "应聚合出与 p1 的会话");
        assertTrue(byPeer.containsKey(p2), "应聚合出与 p2 的会话");
        assertEquals("我给 p1 的消息", byPeer.get(p1).getLastContent());
        assertTrue(byPeer.get(p1).isLastFromMe());
        assertEquals("p2 给我的消息 2", byPeer.get(p2).getLastContent());
        assertFalse(byPeer.get(p2).isLastFromMe());
        assertEquals(2, byPeer.get(p2).getUnreadCount(), "p2 发来的两条都未读");
        assertEquals(0, byPeer.get(p1).getUnreadCount());
        assertTrue(dao.countUnreadTotal(me) >= 2);
    }

    /* ==================== FriendDao ==================== */

    @Test
    @DisplayName("好友关系双向建立与解除，并能判定重复添加")
    void friendRelationship() {
        FriendDao dao = new FriendDao();
        String u1 = RUN + "f1";
        String u2 = RUN + "f2";
        UserDao userDao = new UserDao();
        userDao.save(newUser(u1, "好友1"));
        userDao.save(newUser(u2, "好友2"));

        assertFalse(dao.isFriend(u1, u2));
        assertTrue(dao.addFriendship(u1, u2));
        assertTrue(dao.isFriend(u1, u2), "正向关系应存在");
        assertTrue(dao.isFriend(u2, u1), "反向关系也应存在（互为好友）");
        assertFalse(dao.addFriendship(u1, u2), "重复添加应返回 false");

        assertTrue(dao.findFriendIds(u1).contains(u2));
        List<User> profiles = dao.findFriendProfiles(u1);
        assertTrue(profiles.stream().anyMatch(p -> u2.equals(p.getQqId())));
        for (User profile : profiles) {
            assertNull(profile.getPassword(), "好友资料不得包含口令");
        }

        assertTrue(dao.removeFriendship(u1, u2));
        assertFalse(dao.isFriend(u1, u2));
        assertFalse(dao.isFriend(u2, u1));
    }

    /* ==================== FriendRequestDao ==================== */

    @Test
    @DisplayName("好友申请：创建、去重判定、仅接收方可处理、处理后不可重复处理")
    void friendRequestFlow() {
        FriendRequestDao dao = new FriendRequestDao();
        String from = RUN + "q1";
        String to = RUN + "q2";
        UserDao userDao = new UserDao();
        userDao.save(newUser(from, "申请人"));
        userDao.save(newUser(to, "接收人"));

        FriendRequest request = new FriendRequest();
        request.setFromId(from);
        request.setToId(to);
        long id = dao.create(request);
        assertTrue(id > 0);
        assertEquals(id, request.getId());

        assertTrue(dao.hasPending(from, to));
        assertTrue(dao.countPending(to) >= 1);
        List<FriendRequest> received = dao.findReceived(to, true, 50);
        assertTrue(received.stream().anyMatch(r -> id == r.getId()));
        assertTrue(received.stream().anyMatch(r -> "申请人".equals(r.getFromNickname())),
                "收到的申请应带出申请人昵称");

        assertFalse(dao.updateStatus(id, from, FriendRequest.STATUS_ACCEPTED),
                "申请人不能自己同意自己的申请（越权拦截）");
        assertTrue(dao.updateStatus(id, to, FriendRequest.STATUS_ACCEPTED));
        assertFalse(dao.updateStatus(id, to, FriendRequest.STATUS_REJECTED),
                "已处理的申请不可重复处理");

        FriendRequest stored = dao.findById(id);
        assertEquals(FriendRequest.STATUS_ACCEPTED, stored.getStatus());
        assertEquals("已同意", stored.statusText());
        assertNotNull(stored.getUpdatedAt());
    }

    /* ==================== ConversationStateDao ==================== */

    @Test
    @DisplayName("会话置顶/隐藏状态可 upsert，且不同用户互相隔离")
    void conversationState() {
        ConversationStateDao dao = new ConversationStateDao();
        String me = RUN + "s1";
        String peer = RUN + "s2";

        assertTrue(dao.apply(me, peer, Boolean.TRUE, null));
        ConversationState state = dao.findByUser(me).get(peer);
        assertNotNull(state);
        assertTrue(state.isPinned());
        assertFalse(state.isHidden());

        // 只改 hidden，pinned 应保持不变（upsert 语义）
        assertTrue(dao.apply(me, peer, null, Boolean.TRUE));
        state = dao.findByUser(me).get(peer);
        assertTrue(state.isPinned(), "更新 hidden 不应清掉 pinned");
        assertTrue(state.isHidden());

        assertTrue(dao.findByUser(RUN + "other").isEmpty(), "其它用户视图应相互隔离");

        assertEquals(1, dao.delete(me, peer));
        assertFalse(dao.findByUser(me).containsKey(peer));
    }

    /* ==================== ChatGroupDao ==================== */

    @Test
    @DisplayName("建群写入群与成员（同事务），成员制可判定，成员数为数据库聚合")
    void chatGroupCreation() {
        ChatGroupDao dao = new ChatGroupDao();
        String owner = RUN + "g1";
        String member = RUN + "g2";
        UserDao userDao = new UserDao();
        userDao.save(newUser(owner, "群主"));
        userDao.save(newUser(member, "群成员"));

        new FriendDao().addFriendship(owner,member);
        long groupId = dao.create("测试群-" + RUN, owner, Arrays.asList(member, owner));
        assertTrue(groupId > 0);

        ChatGroup group = dao.findById(groupId);
        assertNotNull(group);
        assertEquals("测试群-" + RUN, group.getName());
        assertEquals(owner, group.getOwnerId());

        List<String> members = dao.findMemberIds(groupId);
        assertEquals(2, members.size(), "群主应自动入群且成员去重: " + members);
        assertTrue(dao.isMember(groupId, owner));
        assertTrue(dao.isMember(groupId, member));
        assertFalse(dao.isMember(groupId, RUN + "not-in-group"), "非成员必须判定为非成员");

        List<ChatGroup> groups = dao.findGroupsOf(member);
        assertTrue(groups.stream().anyMatch(g -> groupId == g.getGroupId()));
        assertTrue(groups.stream().anyMatch(g -> g.getMemberCount() == 2),
                "成员数应来自数据库 COUNT 聚合");
        assertNull(dao.findById(999999999L));
    }

    /* ==================== UserTokenDao ==================== */

    @Test
    @DisplayName("登录令牌：保存、查询、滑动续期、过期清理与登出作废")
    void userTokenLifecycle() {
        UserTokenDao dao = new UserTokenDao();
        String qqId = RUN + "k1";
        new UserDao().save(newUser(qqId, "令牌用户"));

        String token = "token-" + RUN;
        assertTrue(dao.save(new UserToken(token, qqId, LocalDateTime.now().plusHours(1))));

        UserToken loaded = dao.findByToken(token);
        assertNotNull(loaded);
        assertEquals(qqId, loaded.getQqId());
        assertFalse(loaded.isExpired());

        assertTrue(dao.touch(token, LocalDateTime.now().plusHours(48)), "滑动续期应成功");
        assertTrue(dao.findByToken(token).getExpireAt().isAfter(LocalDateTime.now().plusHours(24)),
                "续期后过期时间应被推后");

        String expiredToken = "expired-" + RUN;
        dao.save(new UserToken(expiredToken, qqId, LocalDateTime.now().minusHours(1)));
        assertTrue(dao.findByToken(expiredToken).isExpired());
        assertTrue(dao.deleteExpired() >= 1, "清理任务应删除过期令牌");
        assertNull(dao.findByToken(expiredToken));

        assertTrue(dao.deleteByUser(qqId) >= 1, "登出应作废该用户全部令牌");
        assertNull(dao.findByToken(token));
    }

    /* ==================== 冷数据归档 ==================== */

    @Test
    @DisplayName("归档：已读且超期的消息搬入归档表并从主表删除")
    void archiveReadMessages() throws SQLException {
        MessageDao dao = new MessageDao();
        String sender = RUN + "ar1";
        String receiver = RUN + "ar2";

        Message message = new Message(sender, receiver, "待归档消息");
        message.setClientMsgId("cm-" + RUN + "-archive");
        long msgId = dao.save(message);
        assertTrue(msgId > 0);
        // 必须先标记已读，未读消息不在归档候选范围内
        assertEquals(1, dao.markRead(receiver, sender, msgId));

        LocalDateTime threshold = LocalDateTime.now().plusMinutes(1);
        assertTrue(dao.archiveReadMessages(threshold, 100) >= 1, "应至少归档 1 条");

        boolean visible = dao.findHistory(sender, receiver, null, 10).stream()
                .anyMatch(m -> msgId == m.getMsgId());
        assertTrue(visible, "归档后业务历史仍可见");
        assertEquals("0", com.chat.db.Store.read(c -> com.chat.db.Store.scalar(c,
                "SELECT COUNT(*) FROM messages WHERE msg_id=?", msgId)));

        try (Connection conn = DBUtil.getConnection();
             Statement stmt = conn.createStatement();
             java.sql.ResultSet rs = stmt.executeQuery(
                     "SELECT COUNT(*) AS c FROM messages_archive WHERE msg_id = " + msgId)) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt("c"), "归档表应包含被搬移的消息");
        }
    }
}

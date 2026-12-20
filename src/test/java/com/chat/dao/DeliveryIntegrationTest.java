package com.chat.dao;

import com.chat.db.SchemaMigrator;
import com.chat.db.Store;
import com.chat.entity.*;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;
import static com.chat.db.Store.*;

@EnabledIfEnvironmentVariable(named = "CHAT_RUN_DATABASE_TESTS", matches = "true")
class DeliveryIntegrationTest {
    private final MessageDao messages = new MessageDao();
    private final ChatGroupDao groups = new ChatGroupDao();
    private final String prefix = "d" + UUID.randomUUID().toString().substring(0,8);
    private final String a = prefix + "a", b = prefix + "b", c = prefix + "c", outside = prefix + "d";

    @BeforeAll static void database() throws Exception {
        com.chat.db.TestDatabase.requireDisposable();
        SchemaMigrator.bootstrapAndMigrate();
        assertEquals(14, SchemaMigrator.currentVersion());
    }
    @BeforeEach void people() {
        for (String person : List.of(a,b,c,outside)) createUser(person);
    }

    private void createUser(String id) {
        transaction(conn -> update(conn, "INSERT INTO users(qq_id,nickname,password) VALUES(?,?,'disabled')", id, id));
    }

    private static Message message(String sender, String peer, String body, String key, boolean group) {
        Message m = new Message(sender,peer,body);
        m.setMsgType(group ? Message.TYPE_GROUP : Message.TYPE_PRIVATE);
        m.setClientMsgId(key);
        return m;
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<T> f = workers.submit(() -> { start.await(3, TimeUnit.SECONDS); return first.call(); });
            Future<T> g = workers.submit(() -> { start.await(3, TimeUnit.SECONDS); return second.call(); });
            return List.of(f.get(15, TimeUnit.SECONDS),g.get(15, TimeUnit.SECONDS));
        } finally { workers.shutdownNow(); }
    }

    @Test void accountLookupTreatsUnderscoresAndPercentSignsAsLiteralText() {
        UserDao users = new UserDao();
        String id = prefix + "_x";
        createUser(id);
        createUser(prefix + "ax");
        createUser(prefix + "_x2");
        transaction(conn -> update(conn, "UPDATE users SET nickname=? WHERE qq_id=?", "Z" + prefix + "!%", id));
        assertEquals(id, users.search(id, 1).get(0).getQqId());
        assertEquals(2, users.search(id, 20).size());
        assertEquals(1, users.search(prefix + "!%", 20).size());
        assertTrue(users.search(prefix + "%", 20).isEmpty());
    }

    @Test void sameKeyHasOneCommitAndOneFanout() throws Exception {
        String id = Long.toString(groups.create("test", a, List.of(b,c)));
        Callable<MessageDao.Receipt> send = () -> messages.submit(message(a,id,"会议改期","same",true));
        List<MessageDao.Receipt> receipts = race(send,send);
        assertEquals(1, receipts.stream().filter(r -> r.created).count());
        assertEquals(2, receipts.stream().mapToInt(r -> r.recipients.size()).sum());
        assertEquals(receipts.get(0).message.getMsgId(), receipts.get(1).message.getMsgId());
        assertEquals(receipts.get(0).message.getSendTime(), receipts.get(1).message.getSendTime());
        assertEquals(1, messages.page(b,id,true,null,null,10).items.size());
        assertNull(messages.status(c,"same"));
    }

    @Test void mismatchesDoNotCreateOrDiscloseAnotherSubmission() {
        String id = Long.toString(groups.create("test",a,List.of(b)));
        long first = messages.save(message(a,b,"原文","x",false));
        for (Message changed : List.of(message(a,b,"改文","x",false),message(a,c,"原文","x",false),
                message(a,id,"原文","x",true))) {
            ValidationException e = assertThrows(ValidationException.class, ()->messages.submit(changed));
            assertEquals(ErrorCode.CONFLICT,e.getErrorCode());
        }
        long other = messages.save(message(b,a,"不同作者","x",false));
        assertNotEquals(first,other);
        assertNotEquals(first,messages.save(message(a,b,"大小写","X",false)));
        assertEquals(first,messages.status(a,"x").getMsgId());
        assertEquals(other,messages.status(b,"x").getMsgId());
        assertTrue(messages.page(a,id,true,null,null,10).items.isEmpty());
    }

    @Test void numericCollisionAndCurrentMembershipAreCheckedAtEveryBoundary() {
        long group = groups.create("同号",a,List.of(b,c));
        String peer = Long.toString(group);
        createUser(peer);
        long direct = messages.save(message(peer,b,"个人消息","p",false));
        long shared = messages.save(message(a,peer,"群消息","g",true));
        assertEquals(List.of(direct), ids(messages.findHistory(b,peer,null,5)));
        assertEquals(List.of(shared), ids(messages.page(b,peer,true,null,null,5).items));
        assertEquals(2,messages.findConversations(b).size());
        assertEquals(1,messages.countUnread(b,peer));
        assertEquals(2,messages.countUnreadTotal(b));
        assertEquals(1,messages.markRead(b,peer,true,shared));
        assertEquals(1,messages.countUnreadTotal(b));
        assertEquals(1,messages.countUnreadTotal(c));
        assertThrows(ValidationException.class, ()->messages.markRead(b,peer,true,direct));
        assertThrows(ValidationException.class, ()->messages.page(outside,peer,true,null,null,1));
        assertThrows(ValidationException.class, ()->groups.members(outside,peer));
        assertTrue(messages.findConversations(outside).isEmpty());
        ConversationStateDao prefs = new ConversationStateDao();
        prefs.apply(b,peer,true,true,true,true);
        assertTrue(messages.findConversations(b).stream().filter(Conversation::isGroup)
                .allMatch(v->v.isHidden() && v.isPinned() && v.isMuted()));
        assertTrue(messages.findConversations(b).stream().filter(v->!v.isGroup())
                .noneMatch(v->v.isHidden() || v.isPinned() || v.isMuted()));
        transaction(conn->update(conn,"DELETE FROM group_members WHERE qq_id=? AND group_id=?",a,group));
        assertThrows(ValidationException.class, ()->messages.page(a,peer,true,shared,null,5));
        assertThrows(ValidationException.class, ()->messages.page(a,peer,true,null,0L,5));
        assertThrows(ValidationException.class, ()->messages.status(a,"g"));
        assertThrows(ValidationException.class, ()->messages.submit(message(a,peer,"群消息","g",true)));
        assertTrue(messages.findConversations(a).isEmpty());
    }

    @Test void legacyColdUnreadIsPartOfTheSameAnchorAndReadScope() {
        long group = groups.create("测试群", a, List.of(b));
        for (boolean team : List.of(false, true)) {
            String dest = team ? Long.toString(group) : b;
            String peer = team ? dest : a;
            long cold = messages.save(message(a,dest,"较早记录","cold"+team,team));
            long hot = messages.save(message(a,dest,"较新记录","hot"+team,team));
            transaction(conn -> {
                update(conn,"INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id=?",cold);
                return update(conn,"DELETE FROM messages WHERE msg_id=?",cold);
            });
            assertEquals(cold, messages.page(b,peer,team,null,null,1).firstUnread);
            assertEquals(2,new FriendDao().snapshot(b).unreadTotal);
            messages.markRead(b,peer,team,hot);
            assertEquals(0,new FriendDao().snapshot(b).unreadTotal);
            assertEquals(0,messages.findConversations(b).stream().mapToInt(Conversation::getUnreadCount).sum());
        }
    }

    @Test void exactPaginationSurvivesArchiveAndReplay() {
        List<Long> all = new ArrayList<>();
        for (int i=0;i<5;i++) all.add(messages.save(message(a,b,"分页"+i,"m"+i,false)));
        messages.markRead(b,a,all.get(4));
        List<Long> original = ids(messages.page(b,a,false,all.get(4),null,2).items);
        age(all.get(2));
        assertEquals(1,messages.archiveReadMessages(LocalDateTime.now().minusDays(100),1));
        assertEquals(original,ids(messages.page(b,a,false,all.get(4),null,2).items));
        assertFalse(messages.page(b,a,false,all.get(2),null,2).more);
        assertTrue(messages.page(b,a,false,all.get(3),null,2).more);
        assertFalse(messages.submit(message(a,b,"分页2","m2",false)).created);
        for (long id:all) age(id);
        messages.archiveReadMessages(LocalDateTime.now().minusDays(100),100);
        assertEquals(all,ids(messages.findHistory(b,a,null,5)));
        assertEquals(all.get(4),messages.findConversations(a).get(0).getLastMsgId());
        assertEquals(all.get(2),messages.status(a,"m2").getMsgId());
    }

    private void age(long id) {
        transaction(conn->update(conn,"UPDATE messages SET send_time=? WHERE msg_id=?",
                Timestamp.valueOf(LocalDateTime.now().minusDays(150)),id));
    }
    private List<Long> ids(List<Message> items) {
        return items.stream().map(Message::getMsgId).collect(Collectors.toList());
    }

    @Test void mismatchedArchiveCopyAbortsWithoutDeletingHotRows() {
        long id = messages.save(message(a,b,"原始","arch",false));
        messages.markRead(b,a,id);
        age(id);
        transaction(conn->update(conn,"INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id=?",id));
        transaction(conn->update(conn,"UPDATE messages_archive SET content='different' WHERE msg_id=?",id));
        try {
            assertThrows(Store.Unavailable.class, ()->messages.archiveReadMessages(LocalDateTime.now().minusDays(100),100));
            assertEquals("原始",Store.<String>read(conn->scalar(conn,"SELECT content FROM messages WHERE msg_id=?",id)));
        } finally {
            transaction(conn->update(conn,"UPDATE messages_archive SET content='原始' WHERE msg_id=?",id));
        }
        assertEquals(1,messages.archiveReadMessages(LocalDateTime.now().minusDays(100),100));
        assertEquals(1,messages.findHistory(b,a,null,5).size());
    }

    @Test void seventyOneOfflineThenOneNewMessage() {
        List<Long> ids = new ArrayList<>();
        for (int i=0;i<71;i++) ids.add(messages.save(message(a,b,"离线"+i,"o"+i,false)));
        MessageDao.Page latest = messages.page(b,a,false,null,null,40);
        assertEquals(ids.get(0),latest.firstUnread);
        MessageDao.Page first = messages.page(b,a,false,null,0L,40);
        assertTrue(first.more);
        ids.add(messages.save(message(a,b,"刚到","online",false)));
        MessageDao.Page second = messages.page(b,a,false,null,first.items.get(39).getMsgId(),40);
        List<Long> received = ids(first.items);
        received.addAll(ids(second.items));
        assertEquals(ids,received);
        assertFalse(second.more);
        assertEquals(71,messages.markRead(b,a,ids.get(70)));
        assertEquals(0,messages.markRead(b,a,ids.get(39)));
        assertEquals(1,messages.countUnread(b,a));
    }

    @Test void membershipNormalizationAndCreationRetry() throws Exception {
        Callable<ChatGroupDao.Creation> op = ()->groups.create("讨论组",a,List.of(a,b,b.toUpperCase(Locale.ROOT),c),"create");
        List<ChatGroupDao.Creation> result = race(op,op);
        assertEquals(result.get(0).id,result.get(1).id);
        assertNotEquals(result.get(0).created,result.get(1).created);
        assertEquals(Long.valueOf(result.get(0).id), groups.createdGroupId(a, "create"));
        assertNull(groups.createdGroupId(b, "create"));
        assertNull(groups.createdGroupId(a, "missing"));
        assertEquals(Set.of(a,b,c),Set.copyOf(groups.findMemberIds(result.get(0).id)));
        assertThrows(ValidationException.class,()->groups.create("换名",a,List.of(b,c),"create"));
        assertThrows(ValidationException.class,()->groups.create("其他群",a,List.of(b,prefix+"absent"),"fail"));
        assertEquals(1,groups.findGroupsOf(a).size());
        List<String> people = new ArrayList<>();
        for (int i=0;i<50;i++) { String id=prefix+"i"+i;createUser(id);people.add(id); }
        assertEquals(51,groups.create("满员",a,people,"limit").members.size());
        people.add(b);
        assertThrows(ValidationException.class,()->groups.create("超员",a,people,"tooMany"));
    }

    @Test void concurrentFriendRequestsAndDecisionsDoNotResurrectAfterRemoval() throws Exception {
        FriendRequestDao requests = new FriendRequestDao();
        List<Long> keys = race(()->request(requests,a,b),()->request(requests,b,a));
        assertEquals(1,keys.stream().filter(id->id>0).count());
        long key = Collections.max(keys);
        FriendRequest item = requests.findById(key);
        assertEquals("验证附言",item.getNote());
        String to = item.getToId();
        List<Boolean> changed = race(()->requests.updateStatus(key,to,FriendRequest.STATUS_ACCEPTED),
                ()->requests.updateStatus(key,to,FriendRequest.STATUS_REJECTED));
        assertNotEquals(changed.get(0),changed.get(1));
        FriendDao friends = new FriendDao();
        boolean accepted = requests.findById(key).getStatus()==FriendRequest.STATUS_ACCEPTED;
        assertEquals(accepted,friends.isFriend(a,b));
        assertEquals(accepted,friends.isFriend(b,a));
        if (accepted) friends.removeFriendship(b,a);
        assertFalse(requests.decide(key,to,accepted).changed);
        assertFalse(friends.isFriend(a,b));
        assertFalse(friends.isFriend(b,a));
    }

    private long request(FriendRequestDao requests, String from, String to) {
        FriendRequest item = new FriendRequest();
        item.setFromId(from);item.setToId(to);item.setNote("验证附言");
        try { return requests.create(item); }
        catch (ValidationException e) { assertEquals(ErrorCode.CONFLICT,e.getErrorCode());return 0; }
    }

    @Test void rotationHasOnlyOneSuccessor() throws Exception {
        UserTokenDao sessions = new UserTokenDao();
        UserToken current = token(), left = token(), right = token();
        assertTrue(sessions.save(current));
        List<Boolean> results = race(()->sessions.rotate(current.getToken(),left),()->sessions.rotate(current.getToken(),right));
        assertNotEquals(results.get(0),results.get(1));
        assertNull(sessions.findByToken(current.getToken()));
        assertEquals(1,sessions.deleteByUser(a));
        assertEquals(0,sessions.deleteByUser(a));
    }
    private UserToken token() { return new UserToken(UUID.randomUUID().toString(),a,LocalDateTime.now().plusMinutes(5)); }
}

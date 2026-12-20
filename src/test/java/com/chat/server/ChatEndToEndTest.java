package com.chat.server;

import com.chat.dao.MessageDao;
import com.chat.db.SchemaMigrator;
import com.chat.protocol.Json;
import com.chat.server.router.MessageRouter;
import com.chat.websocket.ChatWebSocketServer;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端集成测试：真实 WebSocket 服务端 + 真实 MySQL。
 *
 * <p>这是本项目最重要的一个测试——它验证的正是改造前彻底断裂的那条链路：</p>
 * <pre>
 * WebSocket 客户端 → ChatWebSocketServer → JsonCodec → MessageRouter
 *      → Handler → DAO → MySQL → 回执 / 转发 → 客户端
 * </pre>
 *
 * <p>覆盖的关键业务流：</p>
 * <ol>
 *     <li><b>注册 → 登录</b>：口令哈希落库与令牌签发；</li>
 *     <li><b>好友申请 → 同意</b>：验证「不能单方面添加好友」的安全边界；</li>
 *     <li><b>发消息 → 落库 → 拉历史</b>：验证刷新后消息仍在（核心诉求）；</li>
 *     <li><b>离线消息</b>：对方不在线时消息仍入库并计入未读；</li>
 *     <li><b>未登录被拒</b>：验证统一登录门禁；</li>
 *     <li><b>登出作废令牌</b>：验证「退出登录」不是心理安慰。</li>
 * </ol>
 *
 * <p>端口使用独立测试端口，数据库使用 surefire 指向的
 * {@code chat_system_test}，因此重复执行不会污染业务数据。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CHAT_RUN_DATABASE_TESTS", matches = "true")
class ChatEndToEndTest {

    /** 测试用 WebSocket 端口（与生产端口隔离）。 */
    private static final int PORT = Integer.getInteger("chat.test.wsPort", 19089);

    private static final String RUN = "e2e" + (System.currentTimeMillis() % 1000000);

    private static ChatWebSocketServer server;

    @BeforeAll
    static void startServer() throws Exception {
        com.chat.db.TestDatabase.requireDisposable();
        SchemaMigrator.bootstrapAndMigrate();
        int handlers = MessageRouter.getInstance().scan("com.chat.server.handler");
        assertTrue(handlers >= 15, "处理器注册数量异常，实际: " + handlers);

        server = new ChatWebSocketServer(PORT);
        server.start();
        // 轮询等待端口就绪，避免依赖固定 sleep 造成偶发失败
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            TestClient probe = new TestClient();
            if (probe.openBlocking(1500)) {
                probe.shutdown();
                return;
            }
        }
        throw new IllegalStateException("WebSocket 服务端未能在 8 秒内启动");
    }

    @AfterAll
    static void stopServer() throws InterruptedException {
        if (server != null) {
            server.shutdown();
        }
    }

    @Test
    void invalidNamesAndEmptyPasswordsCannotCreateOrSilentlyChangeAnAccount() throws Exception {
        String id = RUN + "profile";
        try (TestClient c = newClient()) {
            for (String[] input : new String[][]{{"      ", "同学"}, {"pw123456", "甲\n乙"}, {"pw123456", "\u3000"}}) {
                c.sendBusiness("REGISTER_REQ", payload().add("qqId", id).add("password", input[0])
                        .add("nickname", input[1]).toString());
                assertFalse(payloadOf(c.awaitType("REGISTER_RESP", 5000)).get("success").getAsBoolean());
            }
            registerAndLogin(c, id, "同学", "  keep space  ");
            for (String bad : new String[]{"", "\u200b", "甲\u001b乙"}) {
                c.sendBusiness("PROFILE_UPDATE_REQ", payload().add("nickname", bad).add("signature", "no").toString());
                assertFalse(payloadOf(c.awaitType("PROFILE_UPDATE_RESP", 5000)).get("success").getAsBoolean());
            }
            c.sendBusiness("PROFILE_UPDATE_REQ", payload().add("signature", "正在骑车 🚴").toString());
            JsonObject good = payloadOf(c.awaitType("PROFILE_UPDATE_RESP", 5000));
            assertTrue(good.get("success").getAsBoolean());
            assertEquals("同学", good.get("nickname").getAsString());
            assertEquals("正在骑车 🚴", good.get("signature").getAsString());
        }
    }

    @Test
    @DisplayName("E2E：注册 → 登录 → 好友申请 → 同意 → 私聊落库 → 历史可读 → 已读回执")
    void fullConversationFlow() throws Exception {
        String alice = RUN + "alice";
        String bob = RUN + "bob";

        try (TestClient clientA = newClient(); TestClient clientB = newClient()) {
            // ---- 1. 注册 + 登录两个账号 ----
            registerAndLogin(clientA, alice, "爱丽丝", "pw123456");
            registerAndLogin(clientB, bob, "鲍勃", "pw123456");

            // ---- 2. Alice 发起好友申请（不能直接建立好友关系）----
            clientA.sendBusiness("FRIEND_ADD_REQ", payload().add("qqId", bob).toString());
            JsonObject addResp = clientA.awaitType("FRIEND_ADD_RESP", 5000);
            assertNotNull(addResp, "应收到好友申请响应");
            assertTrue(payloadOf(addResp).get("success").getAsBoolean(), "申请应提交成功");

            // Bob 实时收到申请通知
            JsonObject notify = clientB.awaitType("FRIEND_REQ_NOTIFY", 5000);
            assertNotNull(notify, "被申请方应收到实时通知");
            long requestId = payloadOf(notify).get("requestId").getAsLong();
            assertTrue(requestId > 0);

            // Bob 拉取申请列表，确认能看到
            clientB.sendBusiness("FRIEND_REQ_LIST", "{}");
            JsonObject listResp = clientB.awaitType("FRIEND_REQ_LIST_RESP", 5000);
            assertTrue(payloadOf(listResp).get("success").getAsBoolean());
            assertTrue(payloadOf(listResp).getAsJsonArray("received").size() >= 1);

            // ---- 3. Bob 同意；此时才真正建立双向好友关系 ----
            clientB.sendBusiness("FRIEND_REQ_HANDLE", payload()
                    .add("requestId", requestId).add("accept", true).toString());
            JsonObject handleResp = clientB.awaitType("FRIEND_REQ_HANDLE_RESP", 5000);
            JsonObject handled = payloadOf(handleResp);
            assertTrue(handled.get("success").getAsBoolean(), "处理申请应成功");
            assertTrue(handled.get("friendshipCreated").getAsBoolean(), "同意后应建立好友关系");

            clientA.sendBusiness("FRIEND_LIST_REQ", "{}");
            assertTrue(friendIds(clientA.awaitType("FRIEND_LIST_RESP", 5000)).contains(bob),
                    "Alice 的好友列表应包含 Bob");

            // ---- 4. Alice 发消息，Bob 在线实时收到 ----
            String clientMsgId = "e2e-" + RUN + "-msg1";
            clientA.sendChat("PRIVATE_CHAT", bob, "你好，这是一条真的会落库的消息", clientMsgId);

            JsonObject ack = clientA.awaitType("MSG_ACK", 5000);
            assertNotNull(ack, "发送方应收到落库回执");
            long msgId = payloadOf(ack).get("msgId").getAsLong();
            assertEquals(clientMsgId, payloadOf(ack).get("clientMsgId").getAsString());
            assertTrue(msgId > 0, "回执应携带数据库主键");

            JsonObject incoming = clientB.awaitType("PRIVATE_CHAT", 5000);
            assertNotNull(incoming, "接收方应实时收到消息");
            assertEquals("你好，这是一条真的会落库的消息", incoming.get("content").getAsString());
            assertEquals(msgId, incoming.get("msgId").getAsLong(), "转发帧应携带同一个 msgId");

            // ---- 5. 关键断言：消息真的在 MySQL 里 ----
            long persisted = new MessageDao().findHistory(alice, bob, null, 10).stream()
                    .filter(m -> msgId == m.getMsgId())
                    .count();
            assertEquals(1L, persisted, "消息必须已经写入 MySQL");

            // ---- 6. 历史接口能读到（等价于「刷新页面后仍在」）----
            clientA.sendBusiness("CHAT_HISTORY_REQ", payload()
                    .add("peerId", bob).add("limit", 30).toString());
            JsonObject history = clientA.awaitType("CHAT_HISTORY_RESP", 5000);
            JsonObject historyPayload = payloadOf(history);
            assertTrue(historyPayload.get("success").getAsBoolean());
            assertTrue(containsMsgId(historyPayload.getAsJsonArray("messages"), msgId),
                    "历史接口应返回刚发送的消息");

            clientB.sendBusiness("CONVERSATION_LIST_REQ", "{}");
            JsonObject before = payloadOf(clientB.awaitType("CONVERSATION_LIST_RESP", 5000));
            assertEquals(1, findConversation(before, alice).get("unread").getAsInt());
            assertEquals(1, before.get("unreadTotal").getAsInt());

            // ---- 7. Bob 上报已读 ----
            clientB.sendBusiness("MSG_READ_REQ", payload()
                    .add("peerId", alice).add("lastMsgId", msgId).toString());
            JsonObject readResp = clientB.awaitType("MSG_READ_RESP", 5000);
            assertTrue(payloadOf(readResp).get("success").getAsBoolean());
            assertTrue(payloadOf(readResp).get("updated").getAsInt() >= 1, "至少应标记一条为已读");

            clientB.sendBusiness("CONVERSATION_LIST_REQ", "{}");
            JsonObject after = payloadOf(clientB.awaitType("CONVERSATION_LIST_RESP", 5000));
            assertEquals(0, findConversation(after, alice).get("unread").getAsInt());
            assertEquals(0, after.get("unreadTotal").getAsInt());

            // ---- 8. 会话列表反映最后消息与未读 ----
            clientA.sendBusiness("CONVERSATION_LIST_REQ", "{}");
            JsonObject convPayload = payloadOf(clientA.awaitType("CONVERSATION_LIST_RESP", 5000));
            assertTrue(convPayload.get("success").getAsBoolean());
            JsonObject bobConv = findConversation(convPayload, bob);
            assertNotNull(bobConv, "会话列表应包含与 Bob 的会话");
            assertEquals("你好，这是一条真的会落库的消息", bobConv.get("lastContent").getAsString());
            assertEquals(0, bobConv.get("unread").getAsInt(), "Bob 已读后 Alice 侧未读应为 0");
        }
    }

    @Test
    @DisplayName("E2E：对方离线时消息仍入库并计入未读（上线后可读到）")
    void offlineMessageIsPersisted() throws Exception {
        String sender = RUN + "snd";
        String receiver = RUN + "rcv";

        // 注册双方；接收方随后保持离线
        try (TestClient clientA = newClient()) {
            registerAndLogin(clientA, sender, "发送方", "pw123456");
        }
        try (TestClient probe = newClient()) {
            registerAndLogin(probe, receiver, "接收方", "pw123456");
        }

        try (TestClient clientA = newClient()) {
            login(clientA, sender, "pw123456");
            new com.chat.dao.FriendDao().addFriendship(sender, receiver);
            clientA.sendChat("PRIVATE_CHAT", receiver, "离线消息内容", "e2e-" + RUN + "-offline");
            JsonObject ack = clientA.awaitType("MSG_ACK", 5000);
            assertNotNull(ack, "接收方离线时发送方仍应得到落库回执");
            assertTrue(payloadOf(ack).get("msgId").getAsLong() > 0);
        }

        assertEquals(1, new MessageDao().countUnread(receiver, sender), "离线消息必须计入未读");

        try (TestClient clientB = newClient()) {
            login(clientB, receiver, "pw123456");
            clientB.sendBusiness("CHAT_HISTORY_REQ", payload()
                    .add("peerId", sender).add("limit", 20).toString());
            JsonObject history = clientB.awaitType("CHAT_HISTORY_RESP", 5000);
            assertTrue(historyContainsText(payloadOf(history), "离线消息内容"),
                    "离线消息必须能被接收方读到（刷新 / 重连不丢）");
        }
    }

    @Test
    @DisplayName("E2E：未登录连接发送业务消息被统一门禁拒绝")
    void unauthenticatedRequestIsRejected() throws Exception {
        try (TestClient client = newClient()) {
            client.sendChat("PRIVATE_CHAT", RUN + "nobody", "未登录也敢发", "e2e-" + RUN + "-anon");
            JsonObject error = client.awaitType("ERROR", 5000);
            assertNotNull(error, "未登录发消息应收到错误帧");
            assertEquals("UNAUTHENTICATED", payloadOf(error).get("code").getAsString());
        }
    }

    @Test
    @DisplayName("E2E：令牌可免密登录；登出后令牌立即失效")
    void logoutRevokesToken() throws Exception {
        String qq = RUN + "logout";
        String token;

        // ---- 1. 注册并登录，取得令牌；随后断开（避免与后续登录互相踢下线）----
        try (TestClient client = newClient()) {
            client.sendBusiness("REGISTER_REQ", payload()
                    .add("qqId", qq).add("password", "pw123456").add("nickname", "登出用户").toString());
            assertTrue(payloadOf(client.awaitType("REGISTER_RESP", 5000)).get("success").getAsBoolean());

            client.sendBusiness("LOGIN_REQ", payload()
                    .add("username", qq).add("password", "pw123456").toString());
            JsonObject loginResp = client.awaitType("LOGIN_RESP", 5000);
            token = payloadOf(loginResp).get("token").getAsString();
            assertNotNull(token);
            assertFalse(token.isEmpty());
        }

        // ---- 2. 令牌可完成一次免密登录 ----
        // 说明：同一账号再次登录会（按设计）把旧连接踢下线，
        // 因此每一步都使用独立的连接，避免测试自身触发「重复登录」。
        try (TestClient passwordless = newClient()) {
            passwordless.sendBusiness("LOGIN_REQ", payload().add("token", token).toString());
            JsonObject resp = passwordless.awaitType("LOGIN_RESP", 5000);
            assertTrue(payloadOf(resp).get("success").getAsBoolean(), "有效令牌应能免密登录");

            // ---- 3. 在当前连接上登出 ----
            passwordless.sendBusiness("LOGOUT_REQ", "{}");
            JsonObject logoutResp = passwordless.awaitType("LOGOUT_RESP", 5000);
            assertNotNull(logoutResp, "应收到登出响应");
            assertTrue(payloadOf(logoutResp).get("success").getAsBoolean());
        }

        // ---- 4. 登出后同一令牌必须失效 ----
        // 先直接核对数据库：登出必须物理删除令牌，而不是仅仅断开连接
        org.junit.jupiter.api.Assertions.assertNull(
                new com.chat.dao.UserTokenDao().findByToken(token),
                "登出后令牌摘要必须已从 login_sessions 表删除");

        try (TestClient third = newClient()) {
            third.sendBusiness("LOGIN_REQ", payload().add("token", token).toString());
            JsonObject resp = third.awaitType("LOGIN_RESP", 5000);
            assertNotNull(resp, "应收到登录响应");
            assertFalse(payloadOf(resp).get("success").getAsBoolean(), "已登出的令牌必须失效");
        }
    }

    @Test
    void unreadTotalIncludesVisibleNonFriendsAndGroupsOnly() throws Exception {
        String me = RUN + "viewer", other = RUN + "outside";
        String pass = java.util.UUID.randomUUID().toString();
        try (TestClient viewer = newClient(); TestClient sender = newClient()) {
            registerAndLogin(viewer, me, "成员", pass);
            registerAndLogin(sender, other, "私聊对象", pass);
            sender.sendChat("PRIVATE_CHAT", me, "未加好友", "stranger");
            assertEquals("FRIEND_REQUIRED",payloadOf(sender.awaitType("ERROR",4000)).get("code").getAsString());
            new com.chat.dao.FriendDao().addFriendship(me, other);
            sender.sendChat("PRIVATE_CHAT", me, "好友期间的消息", "unread-direct");
            sender.awaitType("MSG_ACK", 4000);
            String group = String.valueOf(new com.chat.dao.ChatGroupDao().create("群",other,java.util.List.of(me)));
            sender.sendChat("GROUP_CHAT", group, "小组消息", "unread-group");
            sender.awaitType("MSG_ACK", 4000);
            new com.chat.dao.FriendDao().removeFriendship(me,other);
            viewer.sendBusiness("FRIEND_LIST_REQ", "{}");
            JsonObject first = payloadOf(viewer.awaitType("FRIEND_LIST_RESP", 4000));
            assertEquals(0, first.getAsJsonArray("friends").size());
            assertEquals(2, first.get("unreadTotal").getAsInt());
            assertEquals(0, first.get("friendsUnreadTotal").getAsInt());
            new com.chat.dao.FriendDao().addFriendship(me, other);
            com.chat.dao.ConversationStateDao prefs = new com.chat.dao.ConversationStateDao();
            prefs.apply(me, group, true, null, null, true);
            viewer.sendBusiness("FRIEND_LIST_REQ", "{}");
            JsonObject masked = payloadOf(viewer.awaitType("FRIEND_LIST_RESP", 4000));
            assertEquals(1, masked.get("unreadTotal").getAsInt());
            assertEquals(1, masked.get("friendsUnreadTotal").getAsInt());
            assertEquals(1, masked.getAsJsonArray("friends").get(0).getAsJsonObject().get("unread").getAsInt());
            prefs.apply(me, other, false, null, true, null);
            viewer.sendBusiness("FRIEND_LIST_REQ", "{}");
            assertEquals(0,payloadOf(viewer.awaitType("FRIEND_LIST_RESP",4000)).get("unreadTotal").getAsInt());
            viewer.sendBusiness("CONVERSATION_LIST_REQ", "{}");
            assertEquals(0,payloadOf(viewer.awaitType("CONVERSATION_LIST_RESP",4000)).get("unreadTotal").getAsInt());
        }
    }

    @Test
    void bindingReplacementAndLostReceiptRecovery() throws Exception {
        String me = RUN + "bind1", peer = RUN + "bind2";
        String pass = java.util.UUID.randomUUID().toString();
        try (TestClient first = newClient(); TestClient second = newClient(); TestClient other = newClient()) {
            registerAndLogin(first, me, "甲", pass);
            registerAndLogin(other, peer, "乙", pass);
            new com.chat.dao.FriendDao().addFriendship(me,peer);
            first.sendBusiness("LOGIN_REQ", com.chat.protocol.Json.toJson(
                    java.util.Map.of("username",peer,"password",pass)));
            assertEquals("CONFLICT",payloadOf(first.awaitType("LOGIN_RESP",4000)).get("code").getAsString());
            first.sendChat("PRIVATE_CHAT",peer,"一条消息","ack-key");
            JsonObject saved = payloadOf(first.awaitType("MSG_ACK",4000));
            long id = saved.get("msgId").getAsLong();
            assertEquals(me,other.awaitType("PRIVATE_CHAT",3000).get("senderId").getAsString());
            login(second,me,pass);
            first.shutdown();
            second.sendBusiness("MSG_STATUS_REQ","{\"clientMsgId\":\"ack-key\"}");
            JsonObject status = payloadOf(second.awaitType("MSG_STATUS_RESP",4000));
            assertEquals(id,status.getAsJsonObject("message").get("msgId").getAsLong());
            second.sendChat("PRIVATE_CHAT",peer,"一条消息","ack-key");
            JsonObject again = payloadOf(second.awaitType("MSG_ACK",4000));
            assertTrue(again.get("replayed").getAsBoolean());
            assertEquals(saved.get("timestamp"),again.get("timestamp"));
            assertEquals(id,again.get("msgId").getAsLong());
            org.junit.jupiter.api.Assertions.assertNull(other.awaitType("PRIVATE_CHAT",350));
            other.sendChat("PRIVATE_CHAT",me,"仍能收到","after");
            assertEquals("仍能收到",second.awaitType("PRIVATE_CHAT",4000).get("content").getAsString());
            assertTrue(SessionManager.getInstance().isOnline(me));
        }
    }

    @Test
    void loopbackNativeAndWebSocketShareIdentityHistoryAndScope() throws Exception {
        String me = RUN + "wire1", peer = RUN + "wire2", third = RUN + "wire3";
        String pass = java.util.UUID.randomUUID().toString();
        try (TestClient web = newClient(); TestClient setup = newClient(); TestClient nonMember = newClient();
             java.net.ServerSocket listener = new java.net.ServerSocket(0,2,java.net.InetAddress.getByName("127.0.0.1"))) {
            registerAndLogin(setup,me,"TCP",pass);
            registerAndLogin(web,peer,"网页",pass);
            registerAndLogin(nonMember,third,"无权限",pass);
            new com.chat.dao.FriendDao().addFriendship(me,peer);
            new com.chat.dao.FriendDao().addFriendship(third,peer);
            java.util.concurrent.CompletableFuture<Void> finished = java.util.concurrent.CompletableFuture.runAsync(()->{
                try { new ClientHandler(listener.accept()).run(); }
                catch (java.io.IOException e) { throw new java.util.concurrent.CompletionException(e); }
            });
            try (com.chat.client.ChatClient nativeClient = new com.chat.client.ChatClient("127.0.0.1",listener.getLocalPort())) {
                String request = com.chat.protocol.Json.toJson(java.util.Map.of("username",me,
                        "password",pass,"rememberRequested",false));
                nativeClient.send(nativeRequest("LOGIN_REQ",null,request,"login1"));
                com.google.gson.JsonObject session = com.chat.protocol.Json.parseObject(
                        next(nativeClient,"LOGIN_RESP").getContentAsString());
                assertTrue(session.get("success").getAsBoolean());
                assertFalse(session.get("resumeAvailable").getAsBoolean());
                assertFalse(session.has("token"));
                nativeClient.send(nativeRequest("LOGIN_REQ",null,request,"login2"));
                assertEquals("CONFLICT",com.chat.protocol.Json.parseObject(
                        next(nativeClient,"LOGIN_RESP").getContentAsString()).get("code").getAsString());
                String body = "{\"保留\":\"文本\"}\n第二行 👋";
                nativeClient.send(nativeRequest("PRIVATE_CHAT",peer,body,"tcp-to-web"));
                assertEquals("tcp-to-web",next(nativeClient,"MSG_ACK").getClientMsgId());
                assertEquals(body,web.awaitType("PRIVATE_CHAT",4000).get("content").getAsString());
                web.sendChat("PRIVATE_CHAT",me,body,"web-to-tcp");
                assertEquals(body,next(nativeClient,"PRIVATE_CHAT").getContentAsString());
                long group = new com.chat.dao.ChatGroupDao().create("互通",me,java.util.List.of(peer));
                String groupHistory = com.chat.protocol.Json.toJson(java.util.Map.of("peerId",Long.toString(group),"group",true));
                web.sendChat("GROUP_CHAT",Long.toString(group),body,"group-tcp");
                assertEquals(body,next(nativeClient,"GROUP_CHAT").getContentAsString());
                nativeClient.send(nativeRequest("CHAT_HISTORY_REQ",null,groupHistory,"history"));
                assertTrue(historyContainsText(payloadOfContent(next(nativeClient,"CHAT_HISTORY_RESP")),body));
                nonMember.sendBusiness("CHAT_HISTORY_REQ",groupHistory);
                JsonObject rejection = payloadOf(nonMember.awaitType("ERROR",4000));
                assertEquals("FORBIDDEN",rejection.get("code").getAsString());
                assertFalse(rejection.has("messages"));
                long inaccessible = new com.chat.dao.ChatGroupDao().create("其他",third,java.util.List.of(peer));
                nativeClient.send(nativeRequest("CHAT_HISTORY_REQ",null,
                        com.chat.protocol.Json.toJson(java.util.Map.of("peerId",Long.toString(inaccessible),"group",true)),"other"));
                assertEquals("FORBIDDEN",payloadOfContent(next(nativeClient,"ERROR")).get("code").getAsString());
                nativeClient.send(nativeRequest("LOGOUT_REQ",null,"{}","exit"));
                assertEquals("complete",payloadOfContent(next(nativeClient,"LOGOUT_RESP")).get("revocation").getAsString());
            }
            finished.get(5,java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void blockedWebSocketDoesNotHoldGroupOrLoseHistory() throws Exception {
        String owner = RUN + "sq1", blocked = RUN + "sq2", reader = RUN + "sq3";
        String pass = java.util.UUID.randomUUID().toString();
        SessionManager sessions = SessionManager.getInstance();
        try (TestClient a = newClient(); TestClient slow = newClient(); TestClient b = newClient()) {
            registerAndLogin(a,owner,"发信",pass);
            registerAndLogin(slow,blocked,"暂停",pass);
            registerAndLogin(b,reader,"接收",pass);
            new com.chat.dao.FriendDao().addFriendship(owner,reader);
            new com.chat.dao.FriendDao().addFriendship(owner,blocked);
            String group = Long.toString(new com.chat.dao.ChatGroupDao().create(
                    "本机排队",owner,List.of(blocked,reader)));
            slow.paused = true;
            slow.getSocket().setReceiveBufferSize(8192);
            Outbound queue = (Outbound) sessions.getSession(blocked);
            com.chat.protocol.ChatMessage fullPage = nativeRequest("CHAT_HISTORY_RESP", blocked,
                    Json.toJson(java.util.Map.of("content", "文".repeat(380000))),"lab-page");
            // Hold the consumer after one synthetic page, then fill only its application queue.
            queue.send(fullPage);
            assertTrue(slow.stalled.await(4,TimeUnit.SECONDS));
            boolean closed = false;
            try {
                for (int i=0;i<12;i++) queue.send(fullPage);
            } catch (java.io.IOException expected) { closed=true; }
            assertTrue(closed, "slow reader must trip the outbound limit");
            a.sendChat("GROUP_CHAT",group,"仍可发言","during-stall");
            JsonObject receipt=payloadOf(a.awaitType("MSG_ACK",5000));
            assertEquals(receipt.get("msgId"),b.awaitType("GROUP_CHAT",5000).get("msgId"));
            slow.resume.countDown();
            try (TestClient recovered = newClient()) {
                login(recovered,blocked,pass);
                recovered.sendBusiness("CHAT_HISTORY_REQ",Json.toJson(java.util.Map.of("peerId",group,"group",true)));
                JsonArray history=payloadOf(recovered.awaitType("CHAT_HISTORY_RESP",5000)).getAsJsonArray("messages");
                assertEquals(1,history.size());
                assertTrue(containsMsgId(history,receipt.get("msgId").getAsLong()));
            }
        }
    }

    private static JsonObject payloadOfContent(com.chat.protocol.ChatMessage message) {
        return com.chat.protocol.Json.parseObject(message.getContentAsString());
    }

    private static com.chat.protocol.ChatMessage nativeRequest(String type,String peer,String text,String tag) {
        return com.chat.protocol.ChatMessage.builder().type(com.chat.protocol.MessageType.valueOf(type))
                .receiverId(peer).clientMsgId(tag).content(text).build();
    }

    private static com.chat.protocol.ChatMessage next(com.chat.client.ChatClient client,String type) {
        com.chat.protocol.ChatMessage m = client.receive(5000);
        assertNotNull(m, "no native response: "+type);
        assertEquals(type,m.getType().name());
        return m;
    }

    private static JsonObject payloadOf(JsonObject frame) {
        return Json.parseObject(frame.get("content").getAsString());
    }

    /** 新建一个空载荷构造器。 */
    private static Payload payload() {
        return new Payload();
    }

    /**
     * 载荷构造器：把 {@code addProperty} 收敛成链式调用，避免测试代码里
     * 反复出现 {@code JsonObject} 的类型细节。
     */
    private static final class Payload {

        private final JsonObject object = new JsonObject();

        Payload add(String key, String value) {
            object.addProperty(key, value);
            return this;
        }

        Payload add(String key, long value) {
            object.addProperty(key, value);
            return this;
        }

        Payload add(String key, boolean value) {
            object.addProperty(key, value);
            return this;
        }

        @Override
        public String toString() {
            return object.toString();
        }
    }

    private static boolean containsMsgId(JsonArray messages, long msgId) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getAsJsonObject().get("msgId").getAsLong() == msgId) {
                return true;
            }
        }
        return false;
    }

    private static List<String> friendIds(JsonObject frame) {
        List<String> ids = new ArrayList<>();
        JsonArray friends = payloadOf(frame).getAsJsonArray("friends");
        for (int i = 0; i < friends.size(); i++) {
            ids.add(friends.get(i).getAsJsonObject().get("qqId").getAsString());
        }
        return ids;
    }

    private static JsonObject findConversation(JsonObject payload, String peerId) {
        JsonArray conversations = payload.getAsJsonArray("conversations");
        for (int i = 0; i < conversations.size(); i++) {
            JsonObject conversation = conversations.get(i).getAsJsonObject();
            if (peerId.equals(conversation.get("peerId").getAsString())) {
                return conversation;
            }
        }
        return null;
    }

    private static boolean historyContainsText(JsonObject payload, String text) {
        JsonArray messages = payload.getAsJsonArray("messages");
        for (int i = 0; i < messages.size(); i++) {
            if (text.equals(messages.get(i).getAsJsonObject().get("content").getAsString())) {
                return true;
            }
        }
        return false;
    }

    private static TestClient newClient() throws Exception {
        TestClient client = new TestClient();
        if (!client.openBlocking(5000)) {
            throw new IllegalStateException("无法连接到测试服务端");
        }
        return client;
    }

    private static void registerAndLogin(TestClient client, String qqId, String nickname, String password)
            throws InterruptedException {
        client.sendBusiness("REGISTER_REQ", payload()
                .add("qqId", qqId).add("password", password).add("nickname", nickname).toString());
        JsonObject reg = client.awaitType("REGISTER_RESP", 5000);
        assertNotNull(reg, "注册应有响应: " + qqId);
        assertTrue(payloadOf(reg).get("success").getAsBoolean(), "注册应成功: " + qqId);
        login(client, qqId, password);
    }

    private static void login(TestClient client, String qqId, String password) throws InterruptedException {
        client.sendBusiness("LOGIN_REQ", payload()
                .add("username", qqId).add("password", password).toString());
        JsonObject resp = client.awaitType("LOGIN_RESP", 5000);
        assertNotNull(resp, "登录应有响应: " + qqId);
        assertTrue(payloadOf(resp).get("success").getAsBoolean(), "登录应成功: " + qqId);
    }

    /**
     * 测试用 WebSocket 客户端：把收到的帧放入队列，支持按类型等待。
     */
    private static final class TestClient extends WebSocketClient implements AutoCloseable {

        private final LinkedBlockingQueue<JsonObject> queue = new LinkedBlockingQueue<>();
        private volatile boolean paused;
        private final java.util.concurrent.CountDownLatch stalled = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch resume = new java.util.concurrent.CountDownLatch(1);

        /** 暂存非目标类型的帧，便于后续继续查找而不丢帧。 */
        private final List<JsonObject> buffer = Collections.synchronizedList(new ArrayList<>());

        TestClient() throws Exception {
            super(new URI("ws://127.0.0.1:" + PORT));
            addHeader("Origin", "http://127.0.0.1:" + com.chat.config.ProjectConfig.httpPort());
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
            // 无需处理
        }

        @Override
        public void onMessage(String message) {
            if (paused) {
                stalled.countDown();
                try { resume.await(7, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return;
            }
            JsonObject frame = Json.parseObject(message);
            if (frame != null) {
                queue.offer(frame);
            }
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            // 无需处理
        }

        @Override
        public void onError(Exception ex) {
            // 连接失败由 openBlocking 的返回值体现
        }

        boolean openBlocking(int timeoutMs) {
            try {
                return connectBlocking(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        /**
         * 发送一帧结构化业务消息（content 为 JSON 字符串）。
         *
         * @param type        消息类型
         * @param contentJson 载荷 JSON
         */
        void sendBusiness(String type, String contentJson) {
            JsonObject frame = new JsonObject();
            frame.addProperty("type", type);
            frame.addProperty("content", contentJson);
            frame.addProperty("timestamp", System.currentTimeMillis());
            send(frame.toString());
        }

        /**
         * 发送一条聊天消息（content 为纯文本，与浏览器端行为一致）。
         *
         * @param type        消息类型
         * @param receiverId  接收者
         * @param text        正文
         * @param clientMsgId 客户端消息 ID
         */
        void sendChat(String type, String receiverId, String text, String clientMsgId) {
            JsonObject frame = new JsonObject();
            frame.addProperty("type", type);
            frame.addProperty("receiverId", receiverId);
            frame.addProperty("content", text);
            frame.addProperty("clientMsgId", clientMsgId);
            frame.addProperty("timestamp", System.currentTimeMillis());
            send(frame.toString());
        }

        /**
         * 等待指定类型的帧。
         *
         * @param type      期望的消息类型
         * @param timeoutMs 超时毫秒
         * @return 匹配的帧；超时返回 {@code null}
         * @throws InterruptedException 等待被中断时抛出
         */
        JsonObject awaitType(String type, long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                synchronized (buffer) {
                    for (Iterator<JsonObject> it = buffer.iterator(); it.hasNext(); ) {
                        JsonObject frame = it.next();
                        if (type.equals(frame.get("type").getAsString())) {
                            it.remove();
                            return frame;
                        }
                    }
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return null;
                }
                JsonObject frame = queue.poll(remaining, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    return null;
                }
                if (type.equals(frame.get("type").getAsString())) {
                    return frame;
                }
                buffer.add(frame);
            }
        }

        /**
         * 主动关闭并等待连接真正关闭。
         *
         * <p><b>注意：</b>这里刻意<b>不</b>覆盖 {@code close()}——
         * 父类的 {@code closeBlocking()} 内部会调用虚方法 {@code close()}，
         * 若把 {@code close()} 重写为再调用 {@code closeBlocking()}，
         * 就会形成无限递归（StackOverflow）。try-with-resources 使用的
         * 是父类自带的 {@code close()}，行为已足够。</p>
         */
        void shutdown() {
            try {
                super.closeBlocking();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

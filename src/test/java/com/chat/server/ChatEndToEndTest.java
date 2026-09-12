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
class ChatEndToEndTest {

    /** 测试用 WebSocket 端口（与生产端口隔离）。 */
    private static final int PORT = 19089;

    private static final String RUN = "e2e" + (System.currentTimeMillis() % 1000000);

    private static ChatWebSocketServer server;

    @BeforeAll
    static void startServer() throws Exception {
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
            server.stop(500);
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

            // ---- 7. Bob 上报已读 ----
            clientB.sendBusiness("MSG_READ_REQ", payload()
                    .add("peerId", alice).add("lastMsgId", msgId).toString());
            JsonObject readResp = clientB.awaitType("MSG_READ_RESP", 5000);
            assertTrue(payloadOf(readResp).get("success").getAsBoolean());
            assertTrue(payloadOf(readResp).get("updated").getAsInt() >= 1, "至少应标记一条为已读");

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
                "登出后令牌必须已从 user_tokens 表删除");

        try (TestClient third = newClient()) {
            third.sendBusiness("LOGIN_REQ", payload().add("token", token).toString());
            JsonObject resp = third.awaitType("LOGIN_RESP", 5000);
            assertNotNull(resp, "应收到登录响应");
            assertFalse(payloadOf(resp).get("success").getAsBoolean(), "已登出的令牌必须失效");
        }
    }

    /* ==================== 断言与请求辅助 ==================== */

    /** 取出帧载荷（服务端把结构化数据放在 content 的 JSON 字符串里）。 */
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

        /** 暂存非目标类型的帧，便于后续继续查找而不丢帧。 */
        private final List<JsonObject> buffer = Collections.synchronizedList(new ArrayList<>());

        TestClient() throws Exception {
            super(new URI("ws://127.0.0.1:" + PORT));
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
            // 无需处理
        }

        @Override
        public void onMessage(String message) {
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

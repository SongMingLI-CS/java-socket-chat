package com.chat.server;

import com.chat.config.ProjectConfig;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 基础设施层单元测试：{@link ProjectConfig}、{@link RateLimiter}、{@link SessionManager}。
 *
 * <p>这三个组件分别承担「配置可信」「流量可控」「消息可达」，是运行期最容易
 * 出现「看起来正常、实际上悄悄失效」的地方，因此需要直接断言其行为。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
class InfrastructureTest {

    /* ==================== ProjectConfig ==================== */

    @Test
    @DisplayName("敏感配置在日志中被脱敏，绝不出现明文")
    void masksSensitiveValues() {
        String secret = "super-secret-pw";
        String masked = ProjectConfig.mask("chat.db.password", secret);
        assertFalse(masked.contains(secret), "口令不得出现在日志文本中");
        assertTrue(masked.contains(secret.length() + " chars"),
                "应给出长度信息便于排错: " + masked);

        String url = ProjectConfig.mask("chat.db.url", "jdbc:mysql://localhost/x");
        assertTrue(url.contains("******"), "数据库地址不可写入日志");
        assertEquals("(未设置)", ProjectConfig.mask("chat.db.password", null));
    }

    @Test
    @DisplayName("配置键 → 环境变量名转换规则正确")
    void envKeyConversion() {
        assertEquals("CHAT_DB_PASSWORD", ProjectConfig.toEnvKey("chat.db.password"));
        assertEquals("CHAT_SERVER_WS_PORT", ProjectConfig.toEnvKey("chat.server.ws-port"));
    }

    @Test
    @DisplayName("系统属性优先级高于默认值")
    void systemPropertyOverridesDefault() {
        String key = "chat.test.override";
        try {
            System.setProperty(key, "from-sysprop");
            assertEquals("from-sysprop", ProjectConfig.get(key, "fallback"));
            assertEquals("from-sysprop", ProjectConfig.get(key));
        } finally {
            System.clearProperty(key);
        }
        assertEquals("fallback", ProjectConfig.get(key, "fallback"));
        assertNull(ProjectConfig.get(key));
    }

    @Test
    @DisplayName("整数配置非法时回退默认值而不是抛异常")
    void invalidIntFallsBack() {
        System.setProperty("chat.test.badint", "not-a-number");
        try {
            assertEquals(7, ProjectConfig.getInt("chat.test.badint", 7));
        } finally {
            System.clearProperty("chat.test.badint");
        }
    }

    @Test
    @DisplayName("关键配置项都有可用默认值，缺失配置不会导致启动崩溃")
    void criticalDefaultsAreUsable() {
        assertNotNull(ProjectConfig.dbUrl());
        assertTrue(ProjectConfig.dbUrl().startsWith("jdbc:mysql://"));
        assertNotNull(ProjectConfig.dbUser());
        assertTrue(ProjectConfig.socketPort() > 0);
        assertTrue(ProjectConfig.webSocketPort() > 0);
        assertTrue(ProjectConfig.httpPort() > 0);
        assertTrue(ProjectConfig.heartbeatIntervalSeconds() >= 5);
        assertTrue(ProjectConfig.tokenTtlHours() >= 1);
        assertTrue(ProjectConfig.passwordMinLength() >= 1);
        assertTrue(ProjectConfig.rateLimitMaxMessages() >= 1);
        assertTrue(ProjectConfig.rateLimitWindowSeconds() >= 1);
        assertNotNull(ProjectConfig.describe());
    }

    /* ==================== RateLimiter ==================== */

    @Test
    @DisplayName("超出窗口配额的请求被拒绝，窗口内请求被放行")
    void rateLimiterBlocksOverLimit() {
        RateLimiter limiter = RateLimiter.getInstance();
        Object key = new Object();
        int max = ProjectConfig.rateLimitMaxMessages();

        for (int i = 0; i < max; i++) {
            assertTrue(limiter.tryAcquire(key), "第 " + (i + 1) + " 次请求应被放行");
        }
        assertFalse(limiter.tryAcquire(key), "超过配额后必须被拒绝");

        limiter.forget(key);
        assertTrue(limiter.tryAcquire(key), "forget 之后应重新获得配额");
        limiter.forget(key);
    }

    @Test
    @DisplayName("null 键不做限流（无连接上下文时放行）")
    void rateLimiterAllowsNullKey() {
        assertTrue(RateLimiter.getInstance().tryAcquire(null));
    }

    @Test
    @DisplayName("不同连接的配额互不影响")
    void rateLimiterIsPerKey() {
        RateLimiter limiter = RateLimiter.getInstance();
        Object a = new Object();
        Object b = new Object();
        assertTrue(limiter.tryAcquire(a));
        assertTrue(limiter.tryAcquire(b));
        limiter.forget(a);
        limiter.forget(b);
    }

    /* ==================== SessionManager ==================== */

    @Test
    @DisplayName("会话注册、查询、在线判定与注销")
    void sessionLifecycle() {
        SessionManager manager = SessionManager.getInstance();
        String qqId = "test-session-user";
        RecordingSession session = new RecordingSession();

        assertFalse(manager.isOnline(qqId));
        manager.addSession(qqId, session);
        assertTrue(manager.isOnline(qqId));
        assertEquals(session, manager.getSession(qqId));

        manager.removeSession(qqId, session);
        assertFalse(manager.isOnline(qqId));
        assertNull(manager.getSession(qqId));
    }

    @Test
    @DisplayName("向在线用户投递消息成功；向离线用户投递返回 false 且不抛异常")
    void sendToUserBehaviour() {
        SessionManager manager = SessionManager.getInstance();
        String online = "test-online-user";
        String offline = "test-offline-user";
        RecordingSession session = new RecordingSession();

        manager.addSession(online, session);
        try {
            ChatMessage message = ChatMessage.builder()
                    .type(MessageType.PRIVATE_CHAT)
                    .senderId("a")
                    .receiverId(online)
                    .content("hi")
                    .build();
            assertTrue(manager.sendToUser(online, message));
            assertEquals(1, session.sent.size());
            assertEquals("hi", session.sent.get(0).getContentAsString());

            ChatMessage toOffline = ChatMessage.builder()
                    .type(MessageType.PRIVATE_CHAT)
                    .senderId("a")
                    .receiverId(offline)
                    .content("hi")
                    .build();
            assertFalse(manager.sendToUser(offline, toOffline), "离线用户应返回 false");
        } finally {
            manager.removeSession(online, session);
        }
    }

    @Test
    @DisplayName("写出失败时会话被自动清理（断开的连接不会残留在在线表里）")
    void failingSessionIsEvicted() {
        SessionManager manager = SessionManager.getInstance();
        String qqId = "test-failing-user";
        RecordingSession failing = new RecordingSession();
        failing.failOnSend = true;
        manager.addSession(qqId, failing);

        ChatMessage message = ChatMessage.builder()
                .type(MessageType.PRIVATE_CHAT)
                .senderId("a")
                .receiverId(qqId)
                .content("boom")
                .build();
        assertFalse(manager.sendToUser(qqId, message));
        assertFalse(manager.isOnline(qqId), "写失败后应自动注销该会话");
    }

    @Test
    @DisplayName("重复登录会踢掉旧连接，避免同账号双会话错乱")
    void duplicateLoginReplacesOldSession() {
        SessionManager manager = SessionManager.getInstance();
        String qqId = "test-duplicate-user";
        RecordingSession first = new RecordingSession();
        RecordingSession second = new RecordingSession();

        manager.addSession(qqId, first);
        manager.addSession(qqId, second);
        try {
            assertTrue(first.closed.get() > 0, "旧连接必须被关闭");
            assertEquals(second, manager.getSession(qqId));
        } finally {
            manager.removeSession(qqId, second);
        }
    }

    /**
     * 测试用会话实现：把发出的消息收集到列表，便于断言。
     */
    private static final class RecordingSession implements Session {

        private final List<ChatMessage> sent = new ArrayList<>();

        private final AtomicInteger closed = new AtomicInteger();

        /** 为 true 时每次发送都抛 IOException，用于模拟连接已断开。 */
        private boolean failOnSend;

        @Override
        public void send(ChatMessage message) throws IOException {
            if (failOnSend) {
                throw new IOException("模拟连接已断开");
            }
            sent.add(message);
        }

        @Override
        public void close() {
            closed.incrementAndGet();
        }
    }
}

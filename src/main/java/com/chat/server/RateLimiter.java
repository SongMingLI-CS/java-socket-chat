package com.chat.server;

import com.chat.config.ProjectConfig;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * 固定窗口限流器（RateLimiter）。
 *
 * <p>改造前服务端对请求频率<b>没有任何约束</b>：任何人都可以在一次 TCP 连接里
 * 以编程方式高速发送 {@code LOGIN_REQ}／{@code REGISTER_REQ}，
 * 既能暴力猜测口令，也能凭注册接口刷爆 {@code users} 表。</p>
 *
 * <p>本类按<b>连接维度</b>（{@code ChannelContext} 身份）做固定窗口计数：
 * 每个窗口最多允许 {@code chat.server.rateLimit.maxMessagesPerWindow} 条消息，
 * 超出即拒绝并在窗口结束后自动重置。</p>
 *
 * <h2>为什么是固定窗口而不是令牌桶？</h2>
 * <p>固定窗口实现只需两个整数（窗口起点 + 计数），无需后台线程与定时器，
 * 在「防暴力破解 / 防刷表」这一目标下效果足够。代价是窗口边界存在最多 2 倍
 * 的突发容忍度，对本项目可接受；若未来需要更精细的平滑限流，
 * 再替换为令牌桶即可，调用方接口不变。</p>
 *
 * <p>计数表以 {@code System#identityHashCode} 关联的连接为键，并在连接断开时
 * 由 {@link #forget(Object)} 清理，避免长期运行后表项无限增长。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class RateLimiter {

    private static final Logger LOGGER = Logger.getLogger(RateLimiter.class.getName());

    /** 单例（饿汉式）。 */
    private static final RateLimiter INSTANCE = new RateLimiter();

    /** 每个连接一个窗口计数器。 */
    private final Map<Object, Window> windows = new ConcurrentHashMap<>();

    /** 窗口长度（毫秒）。 */
    private final long windowMillis;

    /** 单窗口最大消息数。 */
    private final int maxMessages;

    private RateLimiter() {
        this.windowMillis = ProjectConfig.rateLimitWindowSeconds() * 1000L;
        this.maxMessages = ProjectConfig.rateLimitMaxMessages();
    }

    /**
     * 获取限流器单例。
     *
     * @return 全局唯一实例
     */
    public static RateLimiter getInstance() {
        return INSTANCE;
    }

    /**
     * 尝试消耗一个配额。
     *
     * @param key 限流键（通常传连接上下文对象，按引用比较）
     * @return 允许请求返回 {@code true}；超限返回 {@code false}
     */
    public boolean tryAcquire(Object key) {
        if (key == null) {
            return true;
        }
        Window window = windows.computeIfAbsent(key, k -> new Window());
        long now = System.currentTimeMillis();
        synchronized (window) {
            if (now - window.startTime >= windowMillis) {
                window.startTime = now;
                window.count.set(0);
            }
            int current = window.count.incrementAndGet();
            if (current > maxMessages) {
                LOGGER.fine("触发限流: count=" + current + " max=" + maxMessages);
                return false;
            }
            return true;
        }
    }

    /**
     * 清理某个键的计数（连接断开时调用）。
     *
     * @param key 限流键
     */
    public void forget(Object key) {
        if (key != null) {
            windows.remove(key);
        }
    }

    /**
     * 当前跟踪的连接数（供健康检查/测试使用）。
     *
     * @return 已跟踪键数量
     */
    public int trackedKeys() {
        return windows.size();
    }

    /**
     * 单连接的窗口状态。
     */
    private static final class Window {

        private volatile long startTime = System.currentTimeMillis();

        private final AtomicInteger count = new AtomicInteger();
    }
}

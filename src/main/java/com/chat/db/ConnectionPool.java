package com.chat.db;

import com.chat.config.ProjectConfig;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 轻量 JDBC 连接池（ConnectionPool，线程安全单例）。
 *
 * <p>改造前 {@code DBUtil} 每次调用都执行 {@code DriverManager.getConnection(...)}，
 * 即「一次 SQL 一次 TCP 握手 + 一次 MySQL 认证」。聊天场景下私聊转发、离线消息拉取、
 * 历史查询都会频繁访问数据库，这种做法会迅速耗尽 MySQL 的 {@code max_connections}，
 * 且单条语句延迟被握手成本主导。本类解决该问题：</p>
 *
 * <ul>
 *     <li><b>复用连接</b>：使用完毕不真正关闭，而是归还空闲队列；</li>
 *     <li><b>透明归还</b>：通过 {@link Proxy} 动态代理包装 {@link Connection}，
 *         拦截 {@code close()} 改为归还，既有 DAO 的
 *         {@code try-with-resources} 代码<b>无需改动</b>即可享受池化；</li>
 *     <li><b>借出前校验</b>：用 {@link Connection#isValid(int)} 剔除被服务端
 *         超时切断的失效连接；</li>
 *     <li><b>有界等待</b>：池满时最多等待 {@code chat.db.pool.borrowTimeoutMs}，
 *         超时抛出明确的 {@link SQLException}，而非无限阻塞拖垮调用方线程。</li>
 * </ul>
 *
 * <p><b>已知限制：</b>若调用方执行 {@code conn.unwrap(Connection.class)}，
 * 拿到的是底层真实连接，对其调用 {@code close()} 会真正关闭而非归还。
 * 本项目全部使用原生 JDBC，不涉及此类用法。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class ConnectionPool {

    private static final Logger LOGGER = Logger.getLogger(ConnectionPool.class.getName());

    /** 全局单例（饿汉式，天然线程安全）。 */
    private static final ConnectionPool INSTANCE = new ConnectionPool();

    /** MySQL 8 驱动类名。 */
    private static final String DRIVER = "com.mysql.cj.jdbc.Driver";

    /** 连接有效性校验超时（秒）。 */
    private static final int VALIDATION_TIMEOUT_SECONDS = 2;

    /** 空闲连接队列（后进先出，热连接优先复用）。 */
    private final Deque<Connection> idle = new ArrayDeque<>();

    /** 已创建连接总数（含借出中）。 */
    private final AtomicInteger created = new AtomicInteger();

    /** 当前借出中的连接数。 */
    private final AtomicInteger borrowed = new AtomicInteger();

    /** 池容量上限。 */
    private final int maxSize;

    /** 借连接最长等待毫秒。 */
    private final long borrowTimeoutMs;

    /** 池是否已关闭。 */
    private volatile boolean shutdown;

    private ConnectionPool() {
        this.maxSize = ProjectConfig.dbPoolMaxSize();
        this.borrowTimeoutMs = ProjectConfig.dbPoolBorrowTimeoutMs();
    }

    /**
     * 获取连接池单例。
     *
     * @return 全局唯一实例
     */
    public static ConnectionPool getInstance() {
        return INSTANCE;
    }

    /**
     * 借出一个（已包装的）连接。
     *
     * <p>返回对象的 {@code close()} 被代理为「归还连接池」，可直接用于
     * {@code try-with-resources}。</p>
     *
     * @return 可用的池化连接
     * @throws SQLException 池已关闭、创建失败或等待超时时抛出
     */
    public Connection getConnection() throws SQLException {
        if (shutdown) {
            throw new SQLException("连接池已关闭，无法获取连接");
        }
        long deadline = System.currentTimeMillis() + borrowTimeoutMs;
        while (true) {
            Connection real = pollValid();
            if (real == null) {
                real = tryCreate();
            }
            if (real != null) {
                borrowed.incrementAndGet();
                return wrap(real);
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new SQLException("获取数据库连接超时（" + borrowTimeoutMs + "ms，池上限 "
                        + maxSize + "，当前借出 " + borrowed.get()
                        + "）。请检查是否存在连接泄漏或调大 chat.db.pool.maxSize");
            }
            sleepQuietly(20L);
        }
    }

    /**
     * 归还一个底层连接（由代理的 {@code close()} 触发）。
     *
     * @param real 底层真实连接
     */
    void release(Connection real) {
        borrowed.decrementAndGet();
        if (real == null) {
            return;
        }
        if (shutdown) {
            closeQuietly(real);
            return;
        }
        boolean healthy;
        try {
            // 归还前回滚未提交事务并复位自动提交，避免污染下一个使用者
            if (!real.getAutoCommit()) {
                real.rollback();
                real.setAutoCommit(true);
            }
            healthy = !real.isClosed() && real.isValid(VALIDATION_TIMEOUT_SECONDS);
        } catch (SQLException e) {
            healthy = false;
        }
        if (!healthy) {
            created.decrementAndGet();
            closeQuietly(real);
            return;
        }
        synchronized (idle) {
            idle.push(real);
        }
    }

    /**
     * 从空闲队列取出一个仍然有效的连接；失效连接会被丢弃。
     *
     * @return 可用连接；队列为空或全部失效时返回 {@code null}
     */
    private Connection pollValid() {
        while (true) {
            Connection candidate;
            synchronized (idle) {
                candidate = idle.pollFirst();
            }
            if (candidate == null) {
                return null;
            }
            try {
                if (!candidate.isClosed() && candidate.isValid(VALIDATION_TIMEOUT_SECONDS)) {
                    return candidate;
                }
            } catch (SQLException e) {
                // 视为失效，继续尝试下一个
            }
            created.decrementAndGet();
            closeQuietly(candidate);
        }
    }

    /**
     * 在未超过容量上限时新建一个物理连接。
     *
     * @return 新连接；已达上限时返回 {@code null}
     * @throws SQLException 驱动加载或连接失败时抛出
     */
    private Connection tryCreate() throws SQLException {
        synchronized (this) {
            if (created.get() >= maxSize) {
                return null;
            }
            // 先占位，避免并发下超额创建
            created.incrementAndGet();
        }
        try {
            // 显式加载驱动，兼容未启用 SPI 自动注册的部署环境
            Class.forName(DRIVER);
            return DriverManager.getConnection(ProjectConfig.dbUrl(), ProjectConfig.dbUser(),
                    ProjectConfig.requirePassword());
        } catch (ClassNotFoundException e) {
            created.decrementAndGet();
            throw new SQLException("MySQL 驱动未找到: " + DRIVER, e);
        } catch (SQLException e) {
            created.decrementAndGet();
            throw e;
        }
    }

    /**
     * 用动态代理包装真实连接，拦截 {@code close()} 改为归还。
     *
     * @param real 真实连接
     * @return 代理连接
     */
    private Connection wrap(Connection real) {
        return (Connection) Proxy.newProxyInstance(
                ConnectionPool.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new PooledConnectionHandler(real));
    }

    /**
     * 连接池代理处理器：拦截 {@code close()} 与 {@code isClosed()}，其余方法透传。
     */
    private final class PooledConnectionHandler implements InvocationHandler {

        private final Connection real;

        /** 是否已被归还，防止重复 close 造成计数错乱。 */
        private boolean returned;

        PooledConnectionHandler(Connection real) {
            this.real = real;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("close".equals(name)) {
                if (!returned) {
                    returned = true;
                    release(real);
                }
                return null;
            }
            if ("isClosed".equals(name)) {
                return returned;
            }
            if ("toString".equals(name)) {
                return "PooledConnection[" + real + ", returned=" + returned + "]";
            }
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        }
    }

    /**
     * 关闭连接池，释放所有空闲连接。通常在 JVM 退出钩子中调用。
     */
    public void shutdown() {
        shutdown = true;
        Deque<Connection> pending = new ArrayDeque<>();
        synchronized (idle) {
            pending.addAll(idle);
            idle.clear();
        }
        for (Connection conn : pending) {
            created.decrementAndGet();
            closeQuietly(conn);
        }
        LOGGER.info("连接池已关闭，释放空闲连接 " + pending.size() + " 个");
    }

    /** @return 当前空闲连接数 */
    public int getIdleCount() {
        synchronized (idle) {
            return idle.size();
        }
    }

    /** @return 当前借出中的连接数 */
    public int getBorrowedCount() {
        return borrowed.get();
    }

    /** @return 当前已创建的物理连接总数 */
    public int getCreatedCount() {
        return created.get();
    }

    /** @return 池容量上限 */
    public int getMaxSize() {
        return maxSize;
    }

    /**
     * 探测数据库连通性，返回可读文本（供健康检查与启动日志使用）。
     *
     * @return 形如 {@code "OK"} 或错误说明
     */
    public String healthCheck() {
        try (Connection conn = getConnection()) {
            return conn.isValid(VALIDATION_TIMEOUT_SECONDS) ? "OK" : "INVALID";
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "数据库健康检查失败", e);
            return "ERROR: " + e.getMessage();
        }
    }

    private static void closeQuietly(Connection conn) {
        try {
            conn.close();
        } catch (SQLException ignored) {
            // 关闭失败无需处理
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}


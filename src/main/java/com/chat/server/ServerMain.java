package com.chat.server;

import com.chat.config.ProjectConfig;
import com.chat.dao.UserDao;
import com.chat.db.SchemaMigrator;
import com.chat.server.router.MessageRouter;
import com.chat.util.DBUtil;
import com.chat.websocket.ChatWebSocketServer;
import com.chat.websocket.StaticFileServer;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 服务端启动类（ServerMain）。
 *
 * <p>启动顺序：</p>
 * <ol>
 *     <li><b>加载配置</b>：端口、数据库、限流、安全策略全部来自
 *         {@link ProjectConfig}，不再有硬编码常量；</li>
 *     <li><b>自检与迁移</b>：先校验数据库连通性，再执行版本化迁移，
 *         让「表结构落后于代码」这类问题在启动阶段就暴露；</li>
 *     <li><b>状态归零</b>：把数据库里残留的在线状态重置为离线，
 *         避免上次进程异常退出后用户永远显示在线；</li>
 *     <li><b>初始化路由</b>：反射扫描 Handler 包，完成注解路由注册；</li>
 *     <li><b>启动接入层</b>：原生 Socket、WebSocket、内置静态资源服务；</li>
 *     <li><b>优雅停机</b>：注册 JVM 钩子，释放连接池并停止后台任务。</li>
 * </ol>
 *
 * <p>运行：{@code java -jar target/java-socket-chat-jar-with-dependencies.jar}</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public final class ServerMain {

    private static final Logger LOGGER = Logger.getLogger(ServerMain.class.getName());

    /** 待扫描的 Handler 包名（注解路由初始化）。 */
    private static final String HANDLER_PACKAGE = "com.chat.server.handler";

    /** 客户端连接线程池大小。 */
    private static final int THREAD_POOL_SIZE = 50;

    /** accept 失败后的退避时间（毫秒），避免故障时疯狂空转刷日志。 */
    private static final long ACCEPT_BACKOFF_MILLIS = 200L;

    private ServerMain() {
    }

    /**
     * 服务入口。
     *
     * @param args 命令行参数（当前未使用；配置请通过 {@code -Dchat.*}
     *             系统属性、环境变量或 {@code config/chat.properties} 提供）
     */
    public static void main(String[] args) {
        configureLogging();
        LOGGER.info("启动 java-socket-chat ...");
        LOGGER.info(ProjectConfig.describe());

        if (!checkDatabase()) {
            return;
        }
        if (!migrate()) {
            return;
        }
        resetPresence();

        int handlerCount = MessageRouter.getInstance().scan(HANDLER_PACKAGE);
        LOGGER.info("已注册 " + handlerCount + " 个消息处理器");

        MaintenanceService maintenance = new MaintenanceService();
        maintenance.start();

        ChatWebSocketServer wsServer = startWebSocketServer();
        StaticFileServer staticServer = startStaticServer();
        registerShutdownHook(wsServer, staticServer, maintenance);

        runSocketLoop();
    }

    /**
     * 数据库连通性自检。
     *
     * @return 可用返回 {@code true}；失败时打印修复指引并返回 {@code false}
     */
    private static boolean checkDatabase() {
        String health = DBUtil.healthCheck();
        if ("OK".equals(health)) {
            LOGGER.info("数据库连接正常");
            return true;
        }
        LOGGER.severe("数据库连接失败: " + health);
        LOGGER.severe("请检查 config/chat.properties 中的 chat.db.* 配置（或环境变量 CHAT_DB_*）。");
        System.exit(1);
        return false;
    }

    /**
     * 执行自动建库与版本化迁移。
     *
     * @return 成功返回 {@code true}
     */
    private static boolean migrate() {
        try {
            int applied = SchemaMigrator.bootstrapAndMigrate();
            LOGGER.info("数据库结构版本: V" + SchemaMigrator.currentVersion()
                    + (applied > 0 ? "（本次应用 " + applied + " 个迁移）" : "（无需迁移）"));
            return true;
        } catch (SQLException e) {
            LOGGER.severe("数据库迁移失败: " + e.getMessage());
            System.exit(1);
            return false;
        }
    }

    /**
     * 把数据库中残留的在线状态复位为离线。
     */
    private static void resetPresence() {
        int reset = new UserDao().resetAllStatusToOffline();
        if (reset > 0) {
            LOGGER.info("已重置 " + reset + " 个用户的遗留在线状态");
        }
    }

    /**
     * 启动 WebSocket 接入层（浏览器客户端）。
     *
     * @return WebSocket 服务器实例
     */
    private static ChatWebSocketServer startWebSocketServer() {
        ChatWebSocketServer server = new ChatWebSocketServer(ProjectConfig.webSocketPort());
        server.start();
        return server;
    }

    /**
     * 按配置启动内置静态资源服务器。
     *
     * @return 服务器实例；未启用或启动失败时返回 {@code null}
     */
    private static StaticFileServer startStaticServer() {
        if (!ProjectConfig.httpServerEnabled()) {
            LOGGER.info("已按配置关闭内置静态资源服务（请用 Nginx 等托管 web/ 目录）");
            return null;
        }
        try {
            StaticFileServer server = new StaticFileServer(ProjectConfig.httpPort(), ProjectConfig.webRoot());
            server.start();
            LOGGER.info("前端页面已就绪: http://localhost:" + ProjectConfig.httpPort());
            return server;
        } catch (IOException e) {
            LOGGER.warning("静态资源服务器启动失败: " + e.getMessage());
            return null;
        }
    }

    /**
     * 原生 Socket 接入层：循环 accept，交给有界线程池处理。
     */
    private static void runSocketLoop() {
        int socketPort = ProjectConfig.socketPort();
        ExecutorService pool = Executors.newFixedThreadPool(
                THREAD_POOL_SIZE, new NamedThreadFactory("client-handler"));
        try (ServerSocket serverSocket = new ServerSocket(socketPort)) {
            LOGGER.info("Socket 服务器已启动，监听端口 " + socketPort);
            LOGGER.info("WebSocket 服务器已启动，监听端口 " + ProjectConfig.webSocketPort());
            while (!Thread.currentThread().isInterrupted()) {
                acceptOnce(serverSocket, pool);
            }
        } catch (IOException e) {
            LOGGER.severe("Socket 服务器异常退出: " + e.getMessage());
        } finally {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pool.shutdownNow();
            }
        }
    }

    /**
     * 接受一次连接。
     *
     * <p>关键点：单次 accept 的失败<b>不应终止整个服务</b>。改造前
     * {@code serverSocket.accept()} 抛出的 IOException 会跳出 while 循环并结束
     * main 方法，任何一个异常连接都可能让整个聊天服务下线；现在改为记录日志 +
     * 短暂退避后继续监听。</p>
     *
     * @param serverSocket 监听套接字
     * @param pool         客户端线程池
     */
    private static void acceptOnce(ServerSocket serverSocket, ExecutorService pool) {
        try {
            Socket socket = serverSocket.accept();
            LOGGER.info("新连接: " + socket.getRemoteSocketAddress());
            pool.execute(new ClientHandler(socket));
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "接受连接失败，稍后重试: " + e.getMessage());
            try {
                Thread.sleep(ACCEPT_BACKOFF_MILLIS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        } catch (RuntimeException e) {
            // 线程池已满等情况：同样不能让服务倒下
            LOGGER.log(Level.WARNING, "提交连接任务失败: " + e.getMessage());
        }
    }

    /**
     * 注册 JVM 停机钩子，释放各类资源。
     *
     * @param wsServer     WebSocket 服务器
     * @param staticServer 静态资源服务器（可为 {@code null}）
     * @param maintenance  后台维护任务
     */
    private static void registerShutdownHook(ChatWebSocketServer wsServer,
                                             StaticFileServer staticServer,
                                             MaintenanceService maintenance) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOGGER.info("收到停机信号，正在释放资源 ...");
            maintenance.stop();
            try {
                wsServer.stop(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (staticServer != null) {
                staticServer.stop();
            }
            DBUtil.shutdownPool();
            LOGGER.info("已停机");
        }, "shutdown-hook"));
    }

    /**
     * 按配置调整日志级别与输出格式。
     */
    private static void configureLogging() {
        Level level;
        try {
            level = Level.parse(ProjectConfig.logLevel().toUpperCase());
        } catch (IllegalArgumentException e) {
            level = Level.INFO;
        }
        Logger root = Logger.getLogger("");
        root.setLevel(level);
        for (Handler handler : root.getHandlers()) {
            handler.setLevel(level);
            if (handler instanceof ConsoleHandler) {
                handler.setFormatter(new CommandLineLogFormatter());
            }
        }
    }

    /**
     * 命名的线程工厂，便于在日志/线程转储中区分客户端处理线程。
     */
    private static final class NamedThreadFactory implements ThreadFactory {

        private final AtomicInteger counter = new AtomicInteger(1);

        private final String prefix;

        NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(false);
            return t;
        }
    }
}

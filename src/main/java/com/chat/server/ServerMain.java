package com.chat.server;

import com.chat.config.ProjectConfig;
import com.chat.dao.UserDao;
import com.chat.db.SchemaMigrator;
import com.chat.server.router.MessageRouter;
import com.chat.util.DBUtil;
import com.chat.websocket.ChatWebSocketServer;
import com.chat.websocket.StaticFileServer;
import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.*;

public final class ServerMain implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ServerMain.class.getName());
    private static final LongAdder REJECTED = new LongAdder();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final RequestGate gate = new RequestGate(false);
    private final MaintenanceService maintenance = new MaintenanceService();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0,
            Math.min(128, Math.max(1, ProjectConfig.getInt("chat.server.socket.maxConnections", 40))),
            30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private volatile ServerSocket tcp;
    private volatile ChatWebSocketServer webSocket;
    private volatile StaticFileServer http;
    private String stage = "configuration";

    public static long rejectedConnections() { return REJECTED.sum(); }

    public static void main(String[] args) {
        configureLogging();
        ServerMain server = new ServerMain();
        Thread hook = new Thread(server::close, "chat-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        int exit = 0;
        try {
            server.run(args);
        } catch (Exception failure) {
            String detail = failure instanceof SchemaMigrator.CheckFailure ? " check=" + failure.getMessage() : "";
            Throwable cause = failure.getCause() instanceof java.sql.SQLException ? failure.getCause() : failure;
            if (cause instanceof java.sql.SQLException) detail += " vendor=" + ((java.sql.SQLException) cause).getErrorCode();
            LOG.severe("START_FAILED stage=" + server.stage + " error=" + failure.getClass().getSimpleName() + detail);
            exit = 1;
        } finally {
            server.close();
        }
        if (exit != 0) System.exit(exit);
    }

    private void run(String[] args) throws Exception {
        String action = args.length == 0 ? "serve" : args[0];
        if (args.length > 1 || !Set.of("serve", "--init-db", "--verify-db", "--migrate").contains(action))
            throw new IllegalArgumentException("unknown option");
        if ("serve".equals(action)) ProjectConfig.validateServer();
        ProjectConfig.requirePassword();
        if ("--init-db".equals(action)) {
            stage = "initialize";
            SchemaMigrator.initializeDatabase();
        }
        stage = "database";
        if (!DBUtil.isAvailable()) throw new IllegalStateException("database unavailable");
        stage = "schema";
        boolean verifyOnly = "--verify-db".equals(action) || "serve".equals(action)
                && ProjectConfig.getBoolean("chat.db.verifyOnly", false);
        SchemaMigrator.migrate(verifyOnly, "--verify-db".equals(action));
        int version = SchemaMigrator.currentVersion();
        if (!"serve".equals(action)) {
            LOG.info("SCHEMA_OK V" + version);
            return;
        }
        stage = "handlers";
        MessageRouter router = MessageRouter.getInstance();
        router.scan("com.chat.server.handler");
        router.requireHandlers();
        stage = "listeners";
        if (ProjectConfig.getBoolean("chat.server.socket.enabled", true)) {
            tcp = new ServerSocket();
            tcp.setReuseAddress(true);
            tcp.bind(new InetSocketAddress("127.0.0.1", ProjectConfig.socketPort()), 32);
        }
        if (ProjectConfig.httpServerEnabled()) {
            http = new StaticFileServer(ProjectConfig.httpPort(), ProjectConfig.webRoot());
            http.requireResources();
        }
        webSocket = new ChatWebSocketServer(ProjectConfig.webSocketPort(), gate);
        webSocket.start();
        webSocket.awaitReady();
        stage = "presence";
        new UserDao().resetAllStatusToOffline();
        maintenance.start(() -> logTraffic("TRAFFIC"));
        if (http != null) http.start();
        gate.open();
        LOG.info("READY schema=V" + version + " ws=" + ProjectConfig.webSocketPort()
                + " tcp=" + (tcp == null ? "off" : ProjectConfig.socketPort())
                + (http == null ? "" : " http://127.0.0.1:" + ProjectConfig.httpPort() + "/"));
        stage = "accept";
        if (ProjectConfig.getBoolean("chat.server.stopOnEof", false)) watchInput();
        if (tcp == null) {
            while (!stopping.get()) Thread.sleep(500);
        } else {
            while (!stopping.get()) {
                try { accept(tcp.accept()); }
                catch (SocketException e) { if (!stopping.get()) throw e; }
            }
        }
    }

    private void accept(Socket socket) {
        clients.add(socket);
        try {
            if (stopping.get()) throw new RejectedExecutionException();
            ClientHandler handler = new ClientHandler(socket, gate);
            workers.execute(() -> {
                try { handler.run(); }
                finally { clients.remove(socket); }
            });
        } catch (RuntimeException failure) {
            REJECTED.increment();
            clients.remove(socket);
            closeQuietly(socket);
        }
    }

    // Opt-in for local supervisors. EOF works on Windows without signals or an admin endpoint.
    private void watchInput() {
        Thread eof = new Thread(() -> {
            try { while (System.in.read() >= 0) { /* no console commands */ } }
            catch (IOException ignored) { /* owner closed the pipe */ }
            finally { close(); }
        }, "chat-owner");
        eof.setDaemon(true);
        eof.start();
    }

    private void logTraffic(String event) {
        com.chat.db.ConnectionPool pool = com.chat.db.ConnectionPool.getInstance();
        Runtime runtime = Runtime.getRuntime();
        LOG.info(event + " tcp=" + clients.size()
                + " heapUsed=" + (runtime.totalMemory() - runtime.freeMemory())
                + " heapCommitted=" + runtime.totalMemory() + " heapLimit=" + runtime.maxMemory()
                + " ws=" + (webSocket == null ? 0 : webSocket.getConnections().size())
                + " wsPending=" + (webSocket == null ? 0 : webSocket.pendingHandshakes())
                + " wsCapacityRejected=" + (webSocket == null ? 0 : webSocket.capacityRefusals())
                + " online=" + SessionManager.getInstance().getOnlineCount()
                + " pendingPresence=" + SessionManager.getInstance().pendingPresence()
                + " keys=" + RateLimiter.getInstance().trackedKeys()
                + " handlers=" + gate.active() + " tcpRejected=" + rejectedConnections()
                + " queuedBytes=" + Outbound.pendingBytes() + " oldestMs=" + Outbound.oldestPendingMillis()
                + " outboundRejected=" + Outbound.rejectedCount() + " discarded=" + Outbound.discardedPackets()
                + " dbLeased=" + pool.getBorrowedCount() + " dbWaiting=" + pool.getWaitingCount()
                + " dbAttempts=" + pool.getAttemptCount() + " dbFailures=" + pool.getFailureCount()
                + " dbWaitUsTotal=" + pool.getWaitNanos() / 1000);
    }

    private static void closeQuietly(java.io.Closeable item) {
        try { item.close(); } catch (IOException ignored) {}
    }

    @Override public synchronized void close() {
        if (!stopping.compareAndSet(false, true)) return;
        boolean wasReady = gate.accepting();
        gate.stop();
        if (tcp != null) closeQuietly(tcp);
        if (http != null) http.stop();
        if (wasReady) {
            logTraffic("DRAINING");
            long millis = Math.max(0, Math.min(30000, ProjectConfig.getInt("chat.server.drainMillis", 5000)));
            try {
                if (!gate.drain(millis)) logTraffic("DRAIN_TIMEOUT");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logTraffic("DRAIN_INTERRUPTED");
            }
        }
        maintenance.stop();
        workers.shutdown();
        for (Socket client : clients) closeQuietly(client);
        try {
            if (webSocket != null) webSocket.shutdown();
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            SessionManager sessions = SessionManager.getInstance();
            boolean drained = gate.active() == 0 && Outbound.pendingBytes() == 0 && sessions.getOnlineCount() == 0;
            // Closing a large cohort can evict stale destinations after the final maintenance sweep.
            // Do a single bounded bulk write, not a potentially unbounded loop on a failed database.
            if (wasReady && drained && sessions.pendingPresence() != 0) {
                try {
                    int fixed = new UserDao().resetAllStatusToOffline();
                    sessions.confirmOffline();
                    LOG.info("PRESENCE_RECONCILED rows=" + fixed);
                } catch (RuntimeException unavailable) {
                    LOG.warning("PRESENCE_UNRESOLVED");
                }
            }
            DBUtil.shutdownPool();
            if (wasReady) logTraffic(drained && sessions.pendingPresence() == 0 ? "STOPPED" : "STOP_UNRESOLVED");
        }
    }

    private static void configureLogging() {
        Level level;
        try { level = Level.parse(ProjectConfig.logLevel().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { level = Level.INFO; }
        Logger root = Logger.getLogger("");
        root.setLevel(level);
        Logger.getLogger("com.zaxxer.hikari").setLevel(Level.OFF);
        Logger.getLogger("org.java_websocket").setLevel(Level.OFF);
        for (Handler handler : root.getHandlers()) {
            handler.setLevel(level);
            if (handler instanceof ConsoleHandler) handler.setFormatter(new CommandLineLogFormatter());
        }
    }
}

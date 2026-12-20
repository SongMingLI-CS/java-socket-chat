package com.chat.db;

import com.chat.config.ProjectConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.LongAdder;

/** DAO compatibility boundary. Physical lifetime, validation and lease reset belong to Hikari. */
public final class ConnectionPool {
    private static final ConnectionPool INSTANCE = new ConnectionPool();
    private final LongAdder failures = new LongAdder();
    private final LongAdder waitNanos = new LongAdder();
    private final LongAdder attempts = new LongAdder();
    private volatile HikariDataSource pool;
    private volatile boolean stopped;

    ConnectionPool() {}

    public static ConnectionPool getInstance() { return INSTANCE; }

    private synchronized HikariDataSource source() throws SQLException {
        if (stopped) throw new SQLException("pool stopped");
        if (pool == null) {
            HikariConfig config = new HikariConfig();
            config.setUsername(ProjectConfig.dbUser());
            config.setPassword(ProjectConfig.requirePassword());
            config.setJdbcUrl(ProjectConfig.dbUrl());
            config.setDriverClassName("com.mysql.cj.jdbc.Driver");
            config.setMaximumPoolSize(getMaxSize());
            config.setMinimumIdle(0);
            config.setInitializationFailTimeout(-1);
            long timeout = Math.max(500, ProjectConfig.dbPoolBorrowTimeoutMs());
            config.setConnectionTimeout(timeout);
            config.setValidationTimeout(Math.min(2000, timeout / 2));
            config.addDataSourceProperty("connectTimeout", Long.toString(Math.min(5000, timeout)));
            config.addDataSourceProperty("socketTimeout", "15000");
            config.addDataSourceProperty("allowLoadLocalInfile", "false");
            config.setPoolName("chat-db");
            pool = new HikariDataSource(config);
        }
        return pool;
    }

    public Connection getConnection() throws SQLException {
        long start = System.nanoTime();
        attempts.increment();
        try {
            Connection lease = source().getConnection();
            synchronized (this) {
                if (!stopped) return lease;
            }
            lease.close();
            throw new SQLException("pool stopped while waiting");
        } catch (RuntimeException | SQLException e) {
            failures.increment();
            throw e;
        } finally {
            waitNanos.add(System.nanoTime() - start);
        }
    }

    public void shutdown() {
        HikariDataSource toClose;
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            toClose = pool;
        }
        if (toClose != null) toClose.close();
    }

    private HikariPoolMXBean metrics() { return pool == null ? null : pool.getHikariPoolMXBean(); }
    public int getMaxSize() { return Math.min(256, ProjectConfig.dbPoolMaxSize()); }
    public int getIdleCount() { return metrics() == null ? 0 : metrics().getIdleConnections(); }
    public int getBorrowedCount() { return metrics() == null ? 0 : metrics().getActiveConnections(); }
    public int getCreatedCount() { return metrics() == null ? 0 : metrics().getTotalConnections(); }
    public int getWaitingCount() { return metrics() == null ? 0 : metrics().getThreadsAwaitingConnection(); }
    public long getAttemptCount() { return attempts.sum(); }
    public long getFailureCount() { return failures.sum(); }
    public long getWaitNanos() { return waitNanos.sum(); }

    public String healthCheck() {
        try (Connection c = getConnection()) {
            return c.isValid(2) ? "OK" : "INVALID";
        } catch (SQLException | RuntimeException error) {
            return "UNAVAILABLE";
        }
    }
}

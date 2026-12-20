package com.chat.db;

import java.sql.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "CHAT_RUN_DATABASE_TESTS", matches = "true")
class PoolIntegrationTest {
    @BeforeAll static void isolated() { TestDatabase.requireDisposable(); }
    @Test void closedLeaseCannotChangeNextBorrower() throws Exception {
        ConnectionPool pool = new ConnectionPool();
        try {
            Connection a = pool.getConnection();
            a.setAutoCommit(false);
            a.setReadOnly(true);
            a.close();
            a.close();
            assertTrue(a.isClosed());
            try (Connection b = pool.getConnection()) {
                assertThrows(SQLException.class, () -> a.setAutoCommit(false));
                assertTrue(b.getAutoCommit());
                assertFalse(b.isReadOnly());
                assertEquals(1,pool.getBorrowedCount());
                assertTrue(pool.getCreatedCount()<=pool.getMaxSize());
            }
            assertEquals(0,pool.getBorrowedCount());
            assertEquals(2,pool.getAttemptCount());
        } finally { pool.shutdown(); }
        assertThrows(SQLException.class,pool::getConnection);
        assertEquals(1,pool.getFailureCount());
    }
    @Test void releaseRacingShutdownDoesNotReopenPool() throws Exception {
        ConnectionPool pool = new ConnectionPool();
        Connection lease = pool.getConnection();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> stop = workers.submit(pool::shutdown);
            Future<?> release = workers.submit(() -> { lease.close(); return null; });
            stop.get(10,TimeUnit.SECONDS);release.get(10,TimeUnit.SECONDS);
            assertThrows(SQLException.class,pool::getConnection);
            assertEquals(0,pool.getBorrowedCount());
        } finally { workers.shutdownNow();pool.shutdown(); }
    }

    @Test void saturatedPoolBoundsWaitAndRecoversWithoutAnotherPhysicalConnection() throws Exception {
        String max = "chat.db.pool.maxSize", timeout = "chat.db.pool.borrowTimeoutMs";
        String previousMax = System.getProperty(max), previousTimeout = System.getProperty(timeout);
        ConnectionPool pool = new ConnectionPool();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            System.setProperty(max, "1");
            System.setProperty(timeout, "1100");
            try (Connection first = pool.getConnection()) {
                Future<SQLException> waiting = worker.submit(() -> assertThrows(SQLException.class, pool::getConnection));
                long by = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (pool.getWaitingCount() == 0 && !waiting.isDone() && System.nanoTime() < by) Thread.sleep(10);
                assertEquals(1, pool.getWaitingCount());
                assertEquals(1, pool.getCreatedCount());
                assertTrue(waiting.get(5, TimeUnit.SECONDS) instanceof SQLTransientConnectionException);
                assertTrue(first.isValid(2));
                assertEquals(0, pool.getWaitingCount());
                assertEquals(1, pool.getFailureCount());
            }
            assertEquals("OK", pool.healthCheck());
            assertEquals(0, pool.getBorrowedCount());
            assertEquals(3, pool.getAttemptCount());
            assertTrue(pool.getWaitNanos() > TimeUnit.MILLISECONDS.toNanos(800));
        } finally {
            worker.shutdownNow();
            pool.shutdown();
            if (previousMax == null) System.clearProperty(max); else System.setProperty(max, previousMax);
            if (previousTimeout == null) System.clearProperty(timeout); else System.setProperty(timeout, previousTimeout);
        }
    }
}

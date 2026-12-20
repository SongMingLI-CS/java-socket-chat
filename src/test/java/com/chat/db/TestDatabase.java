package com.chat.db;

import com.chat.config.ProjectConfig;

/** Synthetic schemas only. No implicit connection to a local default instance. */
public final class TestDatabase {
    private TestDatabase() {}
    public static void requireDisposable() {
        String db = ProjectConfig.dbUrl();
        if (!"true".equals(System.getenv("CHAT_RUN_DATABASE_TESTS"))
                || !db.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]{1,5}/[A-Za-z0-9_]+_test[?].*")
                || db.startsWith("jdbc:mysql://127.0.0.1:3306/")) {
            throw new IllegalStateException("tests require a nondefault loopback port and disposable *_test database");
        }
    }
}

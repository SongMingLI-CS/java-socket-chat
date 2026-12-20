package com.chat.server;

import com.chat.config.ProjectConfig;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;

/** Limits expensive verification independently of per-connection frame limits. */
public final class AuthBudget {
    private static final Semaphore SLOTS = new Semaphore(Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors())));
    private static final Map<String, Window> WINDOWS = new LinkedHashMap<>();
    private static final int CAP = 8192;
    private static final long MINUTE = 60_000_000_000L;

    private AuthBudget() {}

    public static synchronized boolean enter(ChannelContext c, String account, boolean signup) {
        String prefix = signup ? "reg:" : "login:";
        if (!permit(prefix + "connection:" + c.generation, 12)) return false;
        if (!permit(prefix + "ip:" + c.source, ProjectConfig.getInt("chat.security.sourcePerMinute", 60))) return false;
        if (account != null && !permit(prefix + "id:" + account.toLowerCase(Locale.ROOT), 10)) return false;
        return SLOTS.tryAcquire();
    }

    public static synchronized void forget(ChannelContext c) {
        WINDOWS.remove("login:connection:" + c.generation);
        WINDOWS.remove("reg:connection:" + c.generation);
    }
    public static void leave() { SLOTS.release(); }

    public static synchronized void success(String id) {
        WINDOWS.remove("login:id:" + id.toLowerCase(Locale.ROOT));
    }

    private static boolean permit(String key, int max) {
        long now = System.nanoTime();
        Window w = WINDOWS.get(key);
        if (w == null || now - w.start > MINUTE) {
            if (WINDOWS.size() >= CAP) WINDOWS.values().removeIf(v -> now - v.start > MINUTE);
            if (WINDOWS.size() >= CAP) return false;
            w = new Window(now);
            WINDOWS.put(key, w);
        }
        return ++w.count <= Math.max(1, max);
    }

    private static final class Window {
        final long start;
        int count;
        Window(long start) { this.start = start; }
    }
}

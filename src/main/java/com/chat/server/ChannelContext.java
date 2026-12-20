package com.chat.server;

import com.chat.protocol.ChatMessage;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** One context is never reused across identities, even after logout. */
public final class ChannelContext {
    private static final ThreadLocal<ChannelContext> CURRENT = new ThreadLocal<>();
    private static final AtomicLong IDS = new AtomicLong();
    public final Object requestLock = new Object();
    public final long generation = IDS.incrementAndGet();
    public final String source;
    private final Session session;
    private volatile String userId;
    private volatile String nickname;
    private volatile boolean closed;
    private String requestTag;

    public ChannelContext(Session session) { this(session, "local"); }
    public ChannelContext(Session session, String source) {
        this.session = session;
        this.source = source;
    }
    public static void bind(ChannelContext context) { CURRENT.set(context); }
    public static ChannelContext current() { return CURRENT.get(); }
    public static void unbind() { CURRENT.remove(); }
    public Session getSession() { return session; }
    public String getCurrentUserId() { return userId; }
    public String getNickname() { return nickname; }
    public void setNickname(String name) { nickname = name; }
    public boolean isLoggedIn() { return userId != null && !closed; }
    public boolean isClosed() { return closed; }
    public void setRequestTag(String value) { requestTag = value; }
    public String requestTag() { return requestTag; }

    synchronized boolean bindIdentity(String id, String name) {
        if (userId != null || closed) return false;
        nickname = name;
        userId = id;
        return true;
    }

    public synchronized boolean expireAnonymous() {
        if (closed || userId != null) return false;
        closed = true;
        return true;
    }
    public synchronized void finish() { closed = true; }
    public void send(ChatMessage message) throws IOException { session.send(message); }
}

package com.chat.server;

import com.chat.dao.UserDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/** One live connection per principal. All login, logout and disconnect paths use the same stripe. */
public final class SessionManager {
    private static final SessionManager INSTANCE = new SessionManager();
    private static final Logger LOG = Logger.getLogger(SessionManager.class.getName());
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final Set<String> dirty = ConcurrentHashMap.newKeySet();
    private final Object[] stripes = new Object[128];

    private SessionManager() {
        for (int i = 0; i < stripes.length; i++) stripes[i] = new Object();
    }

    public static SessionManager getInstance() { return INSTANCE; }
    public Object lock(String id) { return stripes[id.hashCode() & (stripes.length - 1)]; }
    public boolean current(ChannelContext c) {
        return c != null && c.isLoggedIn() && sessions.get(c.getCurrentUserId()) == c.getSession();
    }

    public boolean attach(ChannelContext c, String id, String nickname) {
        synchronized (lock(id)) {
            if (!c.bindIdentity(id, nickname)) return false;
            addSession(id, c.getSession());
            persist(id);
            return true;
        }
    }

    public void addSession(String id, Session session) {
        if (id == null || session == null) throw new IllegalArgumentException("missing session");
        Session previous = sessions.put(id, session);
        if (previous != null && previous != session) previous.replaced();
    }

    public Session getSession(String id) { return sessions.get(id); }

    public void removeSession(String id, Session session) {
        if (id != null && session != null && sessions.remove(id, session)) session.close();
    }

    /** Mark inactive before acknowledging a voluntary logout. Only the owner can detach. */
    public boolean detach(ChannelContext c) {
        String id = c.getCurrentUserId();
        if (id == null) return false;
        synchronized (lock(id)) {
            if (!sessions.remove(id, c.getSession())) return false;
            c.finish();
            persist(id);
            return true;
        }
    }

    public void disconnected(ChannelContext c) {
        if (c == null) return;
        c.finish();
        RateLimiter.getInstance().forget(c);
        AuthBudget.forget(c);
        String id = c.getCurrentUserId();
        if (detach(c)) {
            PresenceNotifier.notifyFriendsOffline(id);
        } else if (id != null && dirty.contains(id)) {
            // A failed presence write to a closing friend can evict their session before onClose.
            // Re-read under the identity lock so a replacement login stays online.
            synchronized (lock(id)) {
                if (dirty.contains(id)) persist(id);
            }
        }
    }

    private void persist(String id) {
        boolean saved = false;
        try { saved = new UserDao().updateStatus(id, isOnline(id) ? User.STATUS_ONLINE : User.STATUS_OFFLINE); }
        catch (RuntimeException ignored) { LOG.warning("presence update deferred"); }
        if (saved) dirty.remove(id);
        else if (dirty.size() < 4096) dirty.add(id);
    }

    public void reconcile() {
        for (String id : dirty) synchronized (lock(id)) { persist(id); }
    }

    void confirmOffline() {
        if (sessions.isEmpty()) dirty.clear();
    }

    public int pendingPresence() { return dirty.size(); }

    public boolean isOnline(String id) { return id != null && sessions.containsKey(id); }
    public int getOnlineCount() { return sessions.size(); }
    public Set<String> getOnlineUsers() { return Set.copyOf(sessions.keySet()); }

    public boolean sendToUser(String id, ChatMessage message) {
        if (id == null || message == null) return false;
        Session target = sessions.get(id);
        if (target == null) return false;
        try {
            target.send(message);
            return true;
        } catch (IOException | RuntimeException failure) {
            if (sessions.remove(id, target)) {
                if (dirty.size() < 4096) dirty.add(id);
                target.close();
            }
            return false;
        }
    }

    public void broadcast(ChatMessage message) {
        for (String id : sessions.keySet()) sendToUser(id, message);
    }
}

package com.chat.server.handler;

/** Within one JVM, preserve commit-to-enqueue order across sends and roster changes.
 * The socket write itself is asynchronous. Database guards protect stored state. */
final class GroupDelivery {
    private static final Object[] LOCKS = new Object[256];
    static {
        for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object();
    }

    private GroupDelivery() {}

    static Object lock(String group) {
        return LOCKS[group.hashCode() & (LOCKS.length - 1)];
    }
}

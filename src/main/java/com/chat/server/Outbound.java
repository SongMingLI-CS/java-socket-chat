package com.chat.server;

import com.chat.protocol.ChatMessage;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * One FIFO per connection. Each accepted packet keeps its reservation until flush, rejection or close.
 * TCP writers never occupy the WebSocket selector or the business executor.
 */
public abstract class Outbound implements Session {
    private static final long GLOBAL_LIMIT = 32L << 20;
    private static final long SESSION_LIMIT = 4L << 20;
    private static final long DEADLINE = TimeUnit.SECONDS.toNanos(10);
    private static final AtomicLong BYTES = new AtomicLong();
    private static final java.util.Set<Outbound> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final LongAdder DISCARDED = new LongAdder();
    private static final LongAdder REJECTED = new LongAdder();
    private static final ScheduledThreadPoolExecutor TIMERS = new ScheduledThreadPoolExecutor(2,
            r -> daemon(r, "chat-deadlines"));
    private static final ExecutorService WRITERS = new ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> daemon(r, "chat-writer"));
    // A WebSocket send hands off to a selector. A busy transport must not pin a native writer.
    // There is at most one queued write task or pending flush check per active session.
    private static final ThreadPoolExecutor ASYNC = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), r -> daemon(r, "chat-ws-write"));
    static { TIMERS.setRemoveOnCancelPolicy(true); }

    private final Deque<Packet> queue = new ArrayDeque<>();
    private boolean closing;
    private boolean closed;
    private long bytes;
    private ScheduledFuture<?> watchdog;
    private ScheduledFuture<?> flushCheck;

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public static long oldestPendingMillis() {
        long millis = 0;
        for (Outbound connection : ACTIVE) millis = Math.max(millis, connection.oldestMillis());
        return millis;
    }
    public static long discardedPackets() { return DISCARDED.sum(); }
    public static long pendingBytes() { return BYTES.get(); }
    public static long rejectedCount() { return REJECTED.sum(); }
    public static ScheduledFuture<?> deadline(Runnable action, long delayMillis) {
        return TIMERS.schedule(action, delayMillis, TimeUnit.MILLISECONDS);
    }

    @FunctionalInterface
    protected interface Write { void run() throws IOException; }

    protected static final class Packet {
        final int size;
        final Write write;
        final long queued = System.nanoTime();
        public Packet(int size, Write write) { this.size = size; this.write = write; }
    }

    protected abstract Packet encode(ChatMessage frame) throws IOException;
    protected abstract void disconnect(boolean graceful);
    protected boolean asynchronous() { return false; }
    protected boolean buffered() { return false; }

    @Override
    public final void send(ChatMessage message) throws IOException {
        Packet packet = encode(message);
        synchronized (this) {
            if (closed || closing) throw new IOException("connection closed");
            if (queue.size() < 128 && bytes + packet.size <= SESSION_LIMIT) {
                if (BYTES.addAndGet(packet.size) <= GLOBAL_LIMIT) {
                    bytes += packet.size;
                    queue.addLast(packet);
                    if (queue.size() > 1) return;
                    ACTIVE.add(this);
                    watchdog = TIMERS.scheduleWithFixedDelay(this::expire, 1, 1, TimeUnit.SECONDS);
                    try {
                        dispatch();
                        return;
                    } catch (RejectedExecutionException ignored) {
                        // The same overload path releases every reservation below.
                    }
                } else BYTES.addAndGet(-packet.size);
            }
        }
        REJECTED.increment();
        close();
        throw new IOException("outbound capacity reached");
    }

    public synchronized long oldestMillis() {
        return queue.isEmpty() ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queue.getFirst().queued);
    }

    private void expire() {
        synchronized (this) {
            if (queue.isEmpty() || System.nanoTime() - queue.getFirst().queued < DEADLINE) return;
        }
        REJECTED.increment();
        close();
    }

    private void dispatch() {
        (asynchronous() ? ASYNC : WRITERS).execute(this::drain);
    }

    // The selector has accepted this packet. Keep it charged until its buffer drains.
    private synchronized void checkLater() {
        if (!closed) flushCheck = TIMERS.schedule(this::checkFlush, 2, TimeUnit.MILLISECONDS);
    }

    private void checkFlush() {
        try {
            synchronized (this) { if (closed) return; }
            if (buffered()) checkLater();
            else if (flushed()) dispatch();
        } catch (RejectedExecutionException full) {
            REJECTED.increment();
            close();
        } catch (RuntimeException broken) {
            close();
        }
    }

    /** Returns true only if a subsequent packet still needs to be written. */
    private boolean flushed() {
        synchronized (this) {
            if (closed) return false;
            int size = queue.removeFirst().size;
            bytes -= size;
            BYTES.addAndGet(-size);
            if (!queue.isEmpty()) return true;
            ACTIVE.remove(this);
            watchdog.cancel(false);
            if (!closing) return false;
        }
        terminate(true);
        return false;
    }

    private void drain() {
        try {
            do {
                Packet next;
                synchronized (this) {
                    if (closed) return;
                    next = queue.getFirst();
                }
                next.write.run();
                if (buffered()) {
                    checkLater();
                    return;
                }
            } while (flushed());
        } catch (RuntimeException | IOException failure) {
            close();
        }
    }

    @Override
    public final void finish() {
        synchronized (this) {
            closing = true;
            if (!queue.isEmpty()) return;
        }
        terminate(true);
    }

    @Override
    public final void close() { terminate(false); }

    private void terminate(boolean graceful) {
        synchronized (this) {
            if (closed) return;
            closed = true;
            if (watchdog != null) watchdog.cancel(false);
            if (flushCheck != null) flushCheck.cancel(false);
            BYTES.addAndGet(-bytes);
            bytes = 0;
            DISCARDED.add(queue.size());
            queue.clear();
            ACTIVE.remove(this);
        }
        disconnect(graceful);
    }
}

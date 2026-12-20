package com.chat.server;

import java.util.concurrent.TimeUnit;

/** Shared by both transports. Admitted handlers may finish during a bounded shutdown. */
public final class RequestGate {
    private boolean accepting;
    private int active;

    public RequestGate(boolean open) { accepting = open; }
    public synchronized void open() { accepting = true; }
    public synchronized void stop() { accepting = false; }
    public synchronized boolean accepting() { return accepting; }
    public synchronized int active() { return active; }

    public boolean dispatch(Runnable handler) {
        synchronized (this) {
            if (!accepting) return false;
            active++;
        }
        try {
            handler.run();
            return true;
        } finally {
            synchronized (this) {
                if (--active == 0) notifyAll();
            }
        }
    }

    public boolean drain(long millis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        synchronized (this) {
            while (active > 0) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
        }
        // The last handler has already submitted its ACK and any fan-out.
        while (Outbound.pendingBytes() != 0) {
            long left = deadline - System.nanoTime();
            if (left <= 0) return false;
            TimeUnit.NANOSECONDS.sleep(Math.min(left, TimeUnit.MILLISECONDS.toNanos(10)));
        }
        return true;
    }
}

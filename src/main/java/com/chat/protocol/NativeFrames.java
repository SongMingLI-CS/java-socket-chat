package com.chat.protocol;

import java.io.*;
import java.util.Set;

/** Legacy, loopback-only transport. Reset byte budgets per read, not per process or stream. */
public final class NativeFrames {
    public static final int CLIENT_LIMIT = 64 * 1024;
    public static final int SERVER_LIMIT = 4 * 1024 * 1024;
    private static final Set<Class<?>> ALLOWED = Set.of(ChatMessage.class, MessageType.class, Enum.class,
            String.class, Long.class, Number.class);
    private final LimitedInput raw;
    private final ObjectInputStream stream;
    private final int limit;

    public NativeFrames(InputStream source, int limit) throws IOException {
        this.limit = limit;
        raw = new LimitedInput(source);
        raw.remaining = 4;
        stream = new ObjectInputStream(raw);
        stream.setObjectInputFilter(info -> {
            if (info.depth() > 6 || info.arrayLength() >= 0) return ObjectInputFilter.Status.REJECTED;
            Class<?> type = info.serialClass();
            if (type == null) return ObjectInputFilter.Status.UNDECIDED;
            return ALLOWED.contains(type) ? ObjectInputFilter.Status.ALLOWED : ObjectInputFilter.Status.REJECTED;
        });
    }

    public ChatMessage next() throws IOException, ClassNotFoundException {
        raw.remaining = limit;
        Object obj = stream.readObject();
        if (!(obj instanceof ChatMessage)) throw new InvalidObjectException("expected message");
        ChatMessage m = (ChatMessage) obj;
        if (m.getType() == null || m.getContent() != null && !(m.getContent() instanceof String)
                || m.getClientMsgId() != null && m.getClientMsgId().length() > 64
                || m.getReceiverId() != null && m.getReceiverId().length() > 20
                || m.getSenderId() != null && m.getSenderId().length() > 20)
            throw new InvalidObjectException("incorrect message shape");
        return m;
    }

    private static final class LimitedInput extends FilterInputStream {
        int remaining;
        LimitedInput(InputStream source) { super(source); }
        private void check() throws IOException {
            if (remaining <= 0) throw new StreamCorruptedException("message too long");
        }
        @Override public int read() throws IOException {
            check();
            int result = super.read();
            if (result >= 0) remaining--;
            return result;
        }
        @Override public int read(byte[] data, int offset, int length) throws IOException {
            if (length == 0) return 0;
            check();
            int count = super.read(data, offset, Math.min(length, remaining));
            if (count > 0) remaining -= count;
            return count;
        }
        @Override public long skip(long n) throws IOException {
            check();
            long count = super.skip(Math.min(remaining, n));
            remaining -= (int) count;
            return count;
        }
    }
}

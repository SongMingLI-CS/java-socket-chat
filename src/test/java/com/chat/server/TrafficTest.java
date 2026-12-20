package com.chat.server;

import com.chat.protocol.*;
import com.chat.websocket.JsonCodec;
import java.io.IOException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TrafficTest {
    static final class Receiver extends Outbound {
        final CountDownLatch writer = new CountDownLatch(1);
        final CountDownLatch flushed = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        final AtomicInteger count = new AtomicInteger();
        @Override protected Packet encode(ChatMessage ignored) {
            return new Packet(1024, () -> {
                try { writer.await(5,TimeUnit.SECONDS); count.incrementAndGet(); flushed.countDown(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
        }
        @Override protected void disconnect(boolean graceful) { writer.countDown(); stopped.countDown(); }
    }

    @Test void shutdownGatesNewRequestsAndDrainsPreviouslyAdmittedWrites() throws Exception {
        RequestGate gate = new RequestGate(false);
        assertFalse(gate.dispatch(() -> fail("started before ready")));
        gate.open();
        CountDownLatch running = new CountDownLatch(1), proceed = new CountDownLatch(1);
        Receiver receiver = new Receiver();
        CompletableFuture<Boolean> work = CompletableFuture.supplyAsync(() -> gate.dispatch(() -> {
            running.countDown();
            try {
                assertTrue(proceed.await(2, TimeUnit.SECONDS));
                receiver.send(new ChatMessage());
            } catch (Exception failure) { throw new AssertionError(failure); }
        }));
        try {
            assertTrue(running.await(2, TimeUnit.SECONDS));
            gate.stop();
            assertFalse(gate.dispatch(() -> fail("admitted after stop")));
            assertEquals(1, gate.active());
            assertFalse(gate.drain(5));
            proceed.countDown();
            assertTrue(work.get(2, TimeUnit.SECONDS));
            assertEquals(0, gate.active());
            assertFalse(gate.drain(20));
            assertTrue(Outbound.oldestPendingMillis() >= 1);
            receiver.writer.countDown();
            assertTrue(gate.drain(2000));
            assertEquals(1, receiver.count.get());
        } finally {
            proceed.countDown();
            receiver.close();
        }
    }

    @Test void failureDoesNotLeavePhantomInFlightWork() throws Exception {
        RequestGate gate = new RequestGate(true);
        assertThrows(IllegalStateException.class, () -> gate.dispatch(() -> { throw new IllegalStateException(); }));
        gate.stop();
        assertTrue(gate.drain(1000));
    }

    @Test void slowReaderIsReleasedAndDoesNotHoldHealthyPeer() throws Exception {
        long base = Outbound.pendingBytes();
        Receiver slow = new Receiver(), fast = new Receiver();
        try {
            for (int i=0;i<128;i++) slow.send(new ChatMessage());
            fast.writer.countDown();
            fast.send(new ChatMessage());
            assertTrue(fast.flushed.await(1,TimeUnit.SECONDS));
            assertThrows(IOException.class,()->slow.send(new ChatMessage()));
            assertTrue(slow.stopped.await(1,TimeUnit.SECONDS));
            fast.finish();
            assertTrue(fast.stopped.await(1,TimeUnit.SECONDS));
            assertEquals(1,fast.count.get());
            assertEquals(base,Outbound.pendingBytes());
        } finally { slow.close();fast.close(); }
    }

    @Test void slowTcpReceiverReleasesBudgetWhileOtherNativeConnectionWorks() throws Exception {
        java.net.InetAddress loopback = java.net.InetAddress.getByName("127.0.0.1");
        try (java.net.ServerSocket listener = new java.net.ServerSocket(0, 2, loopback);
             java.net.Socket paused = new java.net.Socket(loopback, listener.getLocalPort());
             java.net.Socket first = listener.accept();
             java.net.Socket healthy = new java.net.Socket(loopback, listener.getLocalPort());
             java.net.Socket second = listener.accept()) {
            paused.setReceiveBufferSize(8192);
            first.setSendBufferSize(8192);
            healthy.setSoTimeout(3000);
            SocketSession slow = new SocketSession(first), fast = new SocketSession(second);
            try {
                NativeFrames reader = new NativeFrames(healthy.getInputStream(), NativeFrames.SERVER_LIMIT);
                ChatMessage page = ChatMessage.builder().type(MessageType.CHAT_HISTORY_RESP)
                        .content("文".repeat(380000)).build();
                slow.send(page);
                fast.send(ChatMessage.builder().type(MessageType.HEARTBEAT_RESP).content("{}").build());
                assertEquals(MessageType.HEARTBEAT_RESP, reader.next().getType());
                assertThrows(IOException.class, () -> {
                    for (int i=0; i<8; i++) slow.send(page);
                });
                assertTrue(first.isClosed());
                assertFalse(second.isClosed());
                assertTrue(new RequestGate(false).drain(2000));
            } finally {
                slow.close();
                fast.close();
            }
        }
    }

    private static final class BufferedPeer extends Outbound {
        final AtomicInteger writes = new AtomicInteger();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        volatile boolean pending = true;
        @Override protected boolean asynchronous() { return true; }
        @Override protected boolean buffered() { return pending; }
        @Override protected Packet encode(ChatMessage ignored) {
            return new Packet(256, () -> {
                writes.incrementAndGet();
                started.countDown();
            });
        }
        @Override protected void disconnect(boolean graceful) { stopped.countDown(); }
    }

    @Test void webBurstSurvivesTwoHundredConcurrentTransportBuffers() throws Exception {
        long oldBytes = Outbound.pendingBytes(), oldRejected = Outbound.rejectedCount();
        java.util.List<BufferedPeer> peers = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 200; i++) {
                BufferedPeer peer = new BufferedPeer();
                peers.add(peer);
                peer.send(new ChatMessage());
                peer.send(new ChatMessage());
                peer.finish();
            }
            for (BufferedPeer peer : peers) {
                assertTrue(peer.started.await(2, TimeUnit.SECONDS), "a buffered peer blocked another connection");
                assertEquals(1, peer.writes.get(), "second frame left before the first buffer drained");
            }
            assertEquals(oldBytes + 200 * 512, Outbound.pendingBytes());
            assertEquals(oldRejected, Outbound.rejectedCount());
            // An independent native connection must still have access to its writer.
            Receiver nativePeer = new Receiver();
            nativePeer.writer.countDown();
            nativePeer.send(new ChatMessage());
            nativePeer.finish();
            assertTrue(nativePeer.stopped.await(1, TimeUnit.SECONDS));
            peers.get(0).close(); // cancel a scheduled check without releasing the budget twice
            for (BufferedPeer peer : peers) peer.pending = false;
            for (int i = 0; i < peers.size(); i++) {
                BufferedPeer peer = peers.get(i);
                assertTrue(peer.stopped.await(2, TimeUnit.SECONDS));
                assertEquals(i == 0 ? 1 : 2, peer.writes.get());
            }
            assertEquals(oldBytes, Outbound.pendingBytes());
            assertEquals(oldRejected, Outbound.rejectedCount());
        } finally {
            for (BufferedPeer peer : peers) peer.close();
        }
    }

    @Test void finalFramesDrainExactlyOnceBeforeClose() throws Exception {
        Receiver receiver = new Receiver();
        try {
            receiver.send(new ChatMessage());receiver.send(new ChatMessage());
            receiver.finish();
            assertThrows(IOException.class,()->receiver.send(new ChatMessage()));
            assertEquals(1,receiver.stopped.getCount());
            receiver.writer.countDown();
            assertTrue(receiver.stopped.await(1,TimeUnit.SECONDS));
            assertEquals(2,receiver.count.get());
        } finally { receiver.close(); }
    }

    @Test void objectFieldsAndUnsupportedShapesCannotBecomeChatText() {
        assertNull(JsonCodec.toChatMessage("{\"type\":[],\"content\":\"hello\"}"));
        assertNull(JsonCodec.toChatMessage("{\"type\":\"GROUP_CHAT\",\"content\":{}}"));
        assertNull(JsonCodec.toChatMessage("{\"type\":\"HEARTBEAT\",\"timestamp\":false}"));
        assertNull(JsonCodec.toChatMessage("x".repeat(65537)));
    }

    @Test void nativeFrameBudgetIsPerMessageAndRejectsUnexpectedTypes() throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.ObjectOutputStream out = new java.io.ObjectOutputStream(bytes)) {
            for (int i=0;i<70;i++) {
                out.reset();
                out.writeObject(ChatMessage.builder().type(MessageType.PRIVATE_CHAT)
                        .content("文".repeat(1000)).build());
            }
            out.reset();
            out.writeObject(new java.util.ArrayList<>());
        }
        NativeFrames frames = new NativeFrames(new java.io.ByteArrayInputStream(bytes.toByteArray()),
                NativeFrames.CLIENT_LIMIT);
        for (int i=0;i<70;i++) assertEquals(1000,frames.next().getContentAsString().length());
        assertThrows(IOException.class,frames::next);
    }

    @Test void expiryCannotRebindOrRaceWithAnEstablishedIdentity() {
        ChannelContext closed = new ChannelContext(new Receiver());
        assertTrue(closed.expireAnonymous());
        assertFalse(closed.bindIdentity("a","name"));
        ChannelContext active = new ChannelContext(new Receiver());
        assertTrue(active.bindIdentity("a","name"));
        assertFalse(active.expireAnonymous());
        assertFalse(active.bindIdentity("b","different"));
        assertEquals("a",active.getCurrentUserId());
    }
}

package com.chat.websocket;

import com.chat.config.ProjectConfig;
import java.net.InetAddress;
import java.util.List;
import java.util.UUID;
import org.java_websocket.handshake.HandshakeImpl1Client;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HandshakeSourceTest {
    @Test void onlyUnambiguousNumericClientsAreAccepted() {
        for (String s : List.of("", "localhost", "192.0.2", "192.0.2.01", "999.0.0.1", "0.0.0.0", "::", "ff02::1",
                "192.0.2.1:80", "192.0.2.1, 192.0.2.2", "::1%1", "[2001:db8::2]", "2001::db8::", "2a:"))
            assertNull(HandshakeSource.literal(s), s);
        assertNull(HandshakeSource.literal(null));
        assertEquals("192.0.2.1", HandshakeSource.literal("192.0.2.1"));
        assertEquals("192.0.2.1", HandshakeSource.literal("::ffff:192.0.2.1"));
        assertEquals("2001:db8:0:0:0:0:0:2", HandshakeSource.literal("2001:0DB8::2"));
    }

    @Test void directModeIgnoresForwardedHeadersAndProxyModeRejectsUntrustedInput() throws Exception {
        String mode = "chat.security.trustedProxy", secret = "chat.security.proxySecret";
        String oldMode = System.getProperty(mode), oldSecret = System.getProperty(secret);
        InetAddress local = InetAddress.getByName("127.0.0.1");
        HandshakeImpl1Client request = new HandshakeImpl1Client();
        request.setResourceDescriptor("/ws");
        request.put("X-Chat-Client", "192.0.2.1");
        try {
            System.setProperty(mode, "false");
            assertEquals("127.0.0.1", HandshakeSource.resolve(local, request));
            System.setProperty(mode, "true");
            String proof = UUID.randomUUID().toString() + UUID.randomUUID();
            System.setProperty(secret, proof);
            assertFalse(ProjectConfig.mask(secret, proof).contains(proof));
            assertNull(HandshakeSource.resolve(local, request));
            request.put("X-Chat-Proxy", proof);
            assertEquals("192.0.2.1", HandshakeSource.resolve(local, request));
            assertNull(HandshakeSource.resolve(InetAddress.getByName("192.0.2.2"), request));
            request.setResourceDescriptor("/other");
            assertNull(HandshakeSource.resolve(local, request));
            request.setResourceDescriptor("/ws");
            request.put("X-Forwarded-For", "192.0.2.2");
            assertNull(HandshakeSource.resolve(local, request));
        } finally {
            if (oldMode == null) System.clearProperty(mode); else System.setProperty(mode, oldMode);
            if (oldSecret == null) System.clearProperty(secret); else System.setProperty(secret, oldSecret);
        }
    }
}

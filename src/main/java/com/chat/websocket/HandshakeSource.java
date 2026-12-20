package com.chat.websocket;

import com.chat.config.ProjectConfig;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.java_websocket.handshake.ClientHandshake;

/** Only a configured loopback proxy may supply the single client address used by AuthBudget. */
final class HandshakeSource {
    private HandshakeSource() {}

    static String resolve(InetAddress peer, ClientHandshake hello) {
        if (peer == null || !peer.isLoopbackAddress()) return null;
        if (!ProjectConfig.trustedProxy()) return peer.getHostAddress();
        if (!"/ws".equals(hello.getResourceDescriptor())
                || hello.hasFieldValue("Forwarded") || hello.hasFieldValue("X-Forwarded-For")
                || hello.hasFieldValue("X-Real-IP")) return null;
        String expected = ProjectConfig.get("chat.security.proxySecret");
        String proof = hello.getFieldValue("X-Chat-Proxy");
        if (expected == null || proof == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                proof.getBytes(StandardCharsets.UTF_8))) return null;
        return literal(hello.getFieldValue("X-Chat-Client"));
    }

    /** Reject names, port numbers, zones and lists before address parsing. No DNS queries. */
    static String literal(String address) {
        if (address == null || address.isEmpty() || address.length() > 45) return null;
        if (address.indexOf(':') >= 0) {
            if (!address.matches("[0-9A-Fa-f:.]+")) return null;
        } else if (!address.matches("(?:0|[1-9][0-9]{0,2})(?:[.](?:0|[1-9][0-9]{0,2})){3}")) {
            return null;
        } else {
            for (String part : address.split("[.]")) if (Integer.parseInt(part) > 255) return null;
        }
        try {
            InetAddress ip = InetAddress.getByName(address);
            return ip.isMulticastAddress() || ip.isAnyLocalAddress() ? null : ip.getHostAddress();
        } catch (UnknownHostException invalid) {
            return null;
        }
    }
}

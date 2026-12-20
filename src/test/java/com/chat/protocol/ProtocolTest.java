package com.chat.protocol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 协议层单元测试（{@link MessageType} + {@link com.chat.websocket.JsonCodec}）。
 *
 * <p>协议是前后端唯一的契约：枚举名拼错、协议码重复、content 序列化丢字段，
 * 都会表现为「消息发出去了但对方完全没反应」。因此这里重点验证：</p>
 * <ul>
 *     <li>协议码全局唯一，且 {@code fromCode}/{@code fromName} 可逆；</li>
 *     <li>JSON 往返后 {@code msgId}/{@code clientMsgId} 等新增字段不丢失；</li>
 *     <li>非法 JSON 不会抛异常，而是返回 {@code null} 由上层转成错误帧。</li>
 * </ul>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
class ProtocolTest {

    /* ==================== MessageType ==================== */

    @Test
    @DisplayName("协议码全局唯一，防止不同语义共用同一编码")
    void codesAreUnique() {
        Set<Integer> codes = new HashSet<>();
        for (MessageType type : MessageType.values()) {
            assertTrue(codes.add(type.getCode()), "协议码重复: " + type);
        }
    }

    @Test
    @DisplayName("fromCode / fromName 与枚举定义一致")
    void lookupsAreConsistent() {
        for (MessageType type : MessageType.values()) {
            assertEquals(type, MessageType.fromCode(type.getCode()));
            assertEquals(type, MessageType.fromName(type.name()));
            // 名称匹配应忽略大小写
            assertEquals(type, MessageType.fromName(type.name().toLowerCase()));
        }
    }

    @Test
    @DisplayName("未知协议码 / 名称返回 null，而不是抛异常")
    void unknownLookupsReturnNull() {
        assertNull(MessageType.fromCode(-1));
        assertNull(MessageType.fromName("NOT_A_REAL_TYPE"));
        assertNull(MessageType.fromName(null));
    }

    @Test
    @DisplayName("新补齐的类型确实存在于枚举中（群聊 / 历史 / 令牌会话等）")
    void newTypesExist() {
        for (String name : new String[]{
                "HEARTBEAT_RESP", "LOGOUT_REQ", "LOGOUT_RESP",
                "CHAT_HISTORY_REQ", "CHAT_HISTORY_RESP", "MSG_READ_REQ", "MSG_READ_RESP", "MSG_ACK",
                "CONVERSATION_LIST_REQ", "CONVERSATION_LIST_RESP", "CONV_UPDATE_REQ", "CONV_UPDATE_RESP",
                "USER_SEARCH_REQ", "USER_SEARCH_RESP", "PROFILE_UPDATE_REQ", "PROFILE_UPDATE_RESP",
                "FRIEND_REQ_LIST", "FRIEND_REQ_HANDLE", "FRIEND_REQ_NOTIFY",
                "GROUP_CREATE_REQ", "GROUP_LIST_REQ", "ERROR"}) {
            assertTrue(MessageType.fromName(name) != null, "缺少消息类型: " + name);
        }
    }

    /* ==================== ChatMessage ==================== */

    @Test
    @DisplayName("Builder 与 Getter 一致，content 字符串化安全")
    void chatMessageBuilder() {
        ChatMessage message = ChatMessage.builder()
                .type(MessageType.PRIVATE_CHAT)
                .senderId("10001")
                .receiverId("10002")
                .content("你好")
                .status(ChatMessage.STATUS_SEND_SUCCESS)
                .msgId(42L)
                .clientMsgId("c-1")
                .build();
        assertEquals(MessageType.PRIVATE_CHAT, message.getType());
        assertEquals("10001", message.getSenderId());
        assertEquals("10002", message.getReceiverId());
        assertEquals("你好", message.getContentAsString());
        assertEquals(42L, message.getMsgId());
        assertEquals("c-1", message.getClientMsgId());
        assertFalse(message.isGroupChat());
    }

    @Test
    @DisplayName("content 为 null 时 getContentAsString 返回 null（不抛异常）")
    void nullContentIsSafe() {
        ChatMessage message = new ChatMessage();
        assertNull(message.getContentAsString());
    }

    /* ==================== JsonCodec ==================== */

    @Test
    @DisplayName("JSON 往返保留全部字段（含 msgId / clientMsgId）")
    void jsonRoundTripKeepsAllFields() {
        ChatMessage original = ChatMessage.builder()
                .type(MessageType.CHAT_HISTORY_REQ)
                .senderId("10001")
                .receiverId("10002")
                .content("{\"peerId\":\"10002\",\"limit\":30}")
                .timestamp(1700000000000L)
                .status(ChatMessage.STATUS_SEND_PENDING)
                .msgId(7L)
                .clientMsgId("cm-7")
                .build();

        String json = com.chat.websocket.JsonCodec.toJson(original);
        ChatMessage parsed = com.chat.websocket.JsonCodec.toChatMessage(json);

        assertEquals(MessageType.CHAT_HISTORY_REQ, parsed.getType());
        assertEquals("10001", parsed.getSenderId());
        assertEquals("10002", parsed.getReceiverId());
        assertEquals("10001", parsed.getReceiverId() != null ? parsed.getSenderId() : null);
        assertEquals("{\"peerId\":\"10002\",\"limit\":30}", parsed.getContentAsString());
        assertEquals(1700000000000L, parsed.getTimestamp());
        assertEquals(7L, parsed.getMsgId());
        assertEquals("cm-7", parsed.getClientMsgId());
    }

    @Test
    @DisplayName("缺少 msgId / clientMsgId 时解析为 null，不会抛异常")
    void jsonWithoutOptionalFields() {
        String json = "{\"type\":\"HEARTBEAT\",\"senderId\":\"10001\",\"content\":\"{}\"}";
        ChatMessage parsed = com.chat.websocket.JsonCodec.toChatMessage(json);
        assertEquals(MessageType.HEARTBEAT, parsed.getType());
        assertNull(parsed.getMsgId());
        assertNull(parsed.getClientMsgId());
    }

    @Test
    @DisplayName("非法 JSON 与空输入返回 null")
    void invalidJsonReturnsNull() {
        assertNull(com.chat.websocket.JsonCodec.toChatMessage("这不是 JSON"));
        assertNull(com.chat.websocket.JsonCodec.toChatMessage(""));
        assertNull(com.chat.websocket.JsonCodec.toChatMessage(null));
        // 合法 JSON 但 type 未知 → 解析成功但 type 为 null，由路由层拒绝
        assertNull(com.chat.websocket.JsonCodec.toChatMessage("{\"type\":\"NOPE\"}").getType());
    }

    @org.junit.jupiter.api.Test
    void malformedControlFieldsDoNotSilentlySelectADifferentConversation() {
        com.google.gson.JsonObject req = Json.parseObject("{\"group\":\"false\",\"lastMsgId\":4.9,\"peerId\":[\"2\"]}");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Json.readBoolean(req,"group",false));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Json.readLong(req,"lastMsgId",0L));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Json.readString(req,"peerId",null));
        org.junit.jupiter.api.Assertions.assertFalse(Json.readBoolean(req,"missing",false));
    }
}

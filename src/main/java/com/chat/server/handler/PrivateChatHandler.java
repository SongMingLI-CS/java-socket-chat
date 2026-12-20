package com.chat.server.handler;

import com.chat.dao.*;
import com.chat.entity.*;
import com.chat.protocol.*;
import com.chat.server.*;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

@MessageHandler(type = MessageType.PRIVATE_CHAT)
public final class PrivateChatHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        deliver(c, sessions, me, frame, false);
    }

    static void deliver(ChannelContext c, SessionManager sessions, String me, ChatMessage frame, boolean group) {
        if (!(frame.getContent() instanceof String)) throw new ValidationException(ErrorCode.INVALID_REQUEST, "请输入文本");
        Message request = new Message(me, frame.getReceiverId(), frame.getContentAsString());
        request.setMsgType(group ? Message.TYPE_GROUP : Message.TYPE_PRIVATE);
        request.setClientMsgId(frame.getClientMsgId());
        MessageDao.Receipt receipt = new MessageDao().submit(request);
        Message saved = receipt.message;
        long time = ChatHistoryHandler.toEpochMillis(saved.getSendTime());
        JsonObject ack = new JsonObject();
        ack.addProperty("clientMsgId", saved.getClientMsgId());
        ack.addProperty("msgId", saved.getMsgId());
        ack.addProperty("peerId", saved.getToId());
        ack.addProperty("group", group);
        if (group) ack.addProperty("groupId", Long.parseLong(saved.getToId()));
        ack.addProperty("timestamp", time);
        ack.addProperty("status", ChatMessage.STATUS_SEND_SUCCESS);
        ack.addProperty("replayed", !receipt.created);
        Reply.success(c, MessageType.MSG_ACK, me, ack);
        if (!receipt.created) return;
        ChatMessage push = ChatMessage.builder().type(group ? MessageType.GROUP_CHAT : MessageType.PRIVATE_CHAT)
                .senderId(me).receiverId(saved.getToId()).content(saved.getContent()).timestamp(time)
                .msgId(saved.getMsgId()).clientMsgId(saved.getClientMsgId()).status(ChatMessage.STATUS_RECEIVED).build();
        for (String recipient : receipt.recipients) sessions.sendToUser(recipient, push);
    }
}

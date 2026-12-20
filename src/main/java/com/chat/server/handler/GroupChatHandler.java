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

@MessageHandler(type = MessageType.GROUP_CHAT)
public final class GroupChatHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        synchronized (GroupDelivery.lock(MessageDao.peer(frame.getReceiverId(), true))) {
            PrivateChatHandler.deliver(c, sessions, me, frame, true);
        }
    }
}

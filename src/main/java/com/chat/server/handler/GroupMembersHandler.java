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

@MessageHandler(type = MessageType.GROUP_MEMBERS_REQ)
public final class GroupMembersHandler implements MessageProcessor {
    @Override
    public void handle(ChatMessage frame, SessionManager sessions) {
        ChannelContext c = ChannelContext.current();
        String me = c.getCurrentUserId();
        JsonObject req = Json.parseObject(frame.getContentAsString());
        String group = Json.readString(req, "groupId", null);
        MembershipDao.Roster roster = new MembershipDao().roster(me, group);
        List<User> users = roster.members;
        JsonArray people = new JsonArray();
        for (User u : users) {
            JsonObject person = new JsonObject();
            person.addProperty("qqId", u.getQqId());
            person.addProperty("nickname", u.getNickname());
            person.addProperty("avatarUrl", u.getAvatarUrl());
            person.addProperty("online", sessions.isOnline(u.getQqId()));
            people.add(person);
        }
        JsonObject response = new JsonObject();
        response.addProperty("groupId", group);
        response.addProperty("revision", Long.toString(roster.revision));
        response.addProperty("membershipId", Long.toString(roster.membershipId));
        response.addProperty("ownerId", roster.owner);
        response.addProperty("capacity", ChatGroupDao.MAX_INVITES + 1);
        response.add("members", people);
        Reply.success(c, MessageType.GROUP_MEMBERS_RESP, me, response);
    }
}

package com.chat.server.handler;

import com.chat.dao.ChatGroupDao;
import com.chat.entity.ChatGroup;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.util.Validator;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * 群列表处理器（GroupListHandler）。
 *
 * <p>处理 {@code GROUP_LIST_REQ}：返回当前用户加入的全部群（群号、群名、群主、
 * 成员数）。数据来自 {@code chat_groups} 与 {@code group_members} 两表联查，
 * 成员数是数据库侧 {@code COUNT} 聚合，而非前端遍历计算。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.GROUP_LIST_REQ)
public class GroupListHandler implements MessageProcessor {

    private final ChatGroupDao chatGroupDao = new ChatGroupDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.GROUP_LIST_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String key = Validator.checkClientMsgId(Json.readString(request, "creationKey", null));
        Long created = key == null ? null : chatGroupDao.createdGroupId(me, key);
        List<ChatGroup> groups = chatGroupDao.findGroupsOf(me);
        JsonArray array = new JsonArray();
        for (ChatGroup group : groups) {
            JsonObject item = new JsonObject();
            item.addProperty("groupId", group.getGroupId());
            item.addProperty("name", group.getName());
            item.addProperty("ownerId", group.getOwnerId());
            item.addProperty("memberCount", group.getMemberCount());
            item.addProperty("membershipId", Long.toString(group.getMembershipId()));
            item.addProperty("visibleAfterMsgId", group.getVisibleAfterMsgId());
            item.addProperty("isOwner", me.equals(group.getOwnerId()));
            array.add(item);
        }

        JsonObject payload = new JsonObject();
        payload.add("groups", array);
        if (created != null && groups.stream().anyMatch(g -> me.equals(g.getOwnerId()) && created.equals(g.getGroupId()))) {
            payload.addProperty("createdGroupId", created);
        }
        Reply.success(context, MessageType.GROUP_LIST_RESP, me, payload);
    }
}

package com.chat.server.handler;

import com.chat.dao.ChatGroupDao;
import com.chat.dao.ConversationStateDao;
import com.chat.dao.FriendDao;
import com.chat.dao.MessageDao;
import com.chat.dao.UserDao;
import com.chat.entity.ChatGroup;
import com.chat.entity.Conversation;
import com.chat.entity.ConversationState;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话列表处理器（ConversationListHandler）。
 *
 * <p>处理 {@code CONVERSATION_LIST_REQ}：返回「最近会话 + 未读数 + 置顶状态」。</p>
 *
 * <h2>数据来自哪里？</h2>
 * <ul>
 *     <li>会话主体：{@code messages} 表聚合（每个对端取最后一条消息，见
 *         {@link MessageDao#findConversations}）——<b>真实 SQL 聚合</b>，
 *         不是前端把全量消息拉下来自己算；</li>
 *     <li>未读数：同一聚合中的相关子查询 {@code COUNT(*) ... is_read = 0}；</li>
 *     <li>置顶/隐藏：{@code conv_state} 表；</li>
 *     <li>昵称与头像：{@code users} 表按 QQ 号<b>批量</b>查询（避免 N+1）；</li>
 *     <li>群会话：{@code chat_groups} 表取群名。</li>
 * </ul>
 *
 * <p>排序与主流 IM 一致：先「置顶」，再按最后消息时间倒序；被隐藏的会话直接过滤
 * （在 UI 上表现为「删除会话」）。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.CONVERSATION_LIST_REQ)
public class ConversationListHandler implements MessageProcessor {

    private final MessageDao messageDao = new MessageDao();

    private final ConversationStateDao conversationStateDao = new ConversationStateDao();

    private final UserDao userDao = new UserDao();

    private final ChatGroupDao chatGroupDao = new ChatGroupDao();

    private final FriendDao friendDao = new FriendDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.CONVERSATION_LIST_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        List<Conversation> visible = loadVisible(me);
        enrich(visible, sessionManager);
        sort(visible);

        JsonArray array = new JsonArray();
        for (Conversation conversation : visible) {
            array.add(toJson(conversation));
        }
        JsonObject payload = new JsonObject();
        payload.add("conversations", array);
        payload.addProperty("unreadTotal", messageDao.countUnreadTotal(me));
        payload.addProperty("friendCount", friendDao.findFriendIds(me).size());
        Reply.success(context, MessageType.CONVERSATION_LIST_RESP, me, payload);
    }

    /**
     * 聚合会话并剔除被隐藏的项，同时把 {@code conv_state} 中的置顶标记合并进来。
     *
     * @param me 当前用户
     * @return 可见会话列表
     */
    private List<Conversation> loadVisible(String me) {
        List<Conversation> conversations = messageDao.findConversations(me);
        Map<String, ConversationState> states = conversationStateDao.findByUser(me);
        List<Conversation> visible = new ArrayList<>();
        for (Conversation conversation : conversations) {
            ConversationState state = states.get(conversation.getPeerId());
            if (state != null && state.isHidden()) {
                continue;
            }
            if (state != null) {
                conversation.setPinned(state.isPinned());
            }
            visible.add(conversation);
        }
        return visible;
    }

    /**
     * 批量补全对端资料：私聊取昵称/头像/在线态，群聊取群名。
     *
     * <p>先收集全部对端 ID 再各发起一次 {@code IN} / 单条查询，
     * 而不是在循环里逐个查库——后者在会话较多时会退化成 N+1 查询。</p>
     *
     * @param conversations  会话列表
     * @param sessionManager 会话管理器（判定在线态）
     */
    private void enrich(List<Conversation> conversations, SessionManager sessionManager) {
        List<String> userPeerIds = new ArrayList<>();
        List<Long> groupIds = new ArrayList<>();
        for (Conversation conversation : conversations) {
            if (conversation.isGroup()) {
                try {
                    groupIds.add(Long.parseLong(conversation.getPeerId()));
                } catch (NumberFormatException ignored) {
                    // 非数字群号，跳过资料补全
                }
            } else {
                userPeerIds.add(conversation.getPeerId());
            }
        }
        Map<String, User> profiles = new HashMap<>();
        for (User user : userDao.findProfilesByIds(userPeerIds)) {
            profiles.put(user.getQqId(), user);
        }
        Map<String, ChatGroup> groups = new HashMap<>();
        for (Long groupId : groupIds) {
            ChatGroup group = chatGroupDao.findById(groupId);
            if (group != null) {
                groups.put(String.valueOf(groupId), group);
            }
        }

        for (Conversation conversation : conversations) {
            if (conversation.isGroup()) {
                ChatGroup group = groups.get(conversation.getPeerId());
                conversation.setPeerName(group != null ? group.getName() : ("群 " + conversation.getPeerId()));
                conversation.setPeerOnline(true);
            } else {
                User user = profiles.get(conversation.getPeerId());
                conversation.setPeerName(user != null ? user.getNickname() : conversation.getPeerId());
                if (user != null) {
                    conversation.setAvatarUrl(user.getAvatarUrl());
                }
                conversation.setPeerOnline(sessionManager.isOnline(conversation.getPeerId()));
            }
        }
    }

    /**
     * 排序：置顶优先 → 最后消息时间倒序 → msgId 倒序（保证时间相同时顺序稳定）。
     *
     * @param conversations 会话列表（原地排序）
     */
    private void sort(List<Conversation> conversations) {
        conversations.sort(Comparator
                .comparing(Conversation::isPinned).reversed()
                .thenComparing(Conversation::getLastTime,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Conversation::getLastMsgId,
                        Comparator.nullsLast(Comparator.reverseOrder())));
    }

    /**
     * 会话 → JSON。
     *
     * @param conversation 会话
     * @return JSON 对象
     */
    private JsonObject toJson(Conversation conversation) {
        JsonObject json = new JsonObject();
        json.addProperty("peerId", conversation.getPeerId());
        json.addProperty("peerName", conversation.getPeerName());
        json.addProperty("avatarUrl", conversation.getAvatarUrl());
        json.addProperty("lastMsgId", conversation.getLastMsgId());
        json.addProperty("lastContent", conversation.getLastContent());
        json.addProperty("lastFromMe", conversation.isLastFromMe());
        json.addProperty("unread", conversation.getUnreadCount());
        json.addProperty("pinned", conversation.isPinned());
        json.addProperty("group", conversation.isGroup());
        json.addProperty("online", conversation.isPeerOnline());
        json.addProperty("timestamp", ChatHistoryHandler.toEpochMillis(conversation.getLastTime()));
        return json;
    }
}

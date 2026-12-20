package com.chat.server.handler;

import com.chat.dao.FriendDao;
import com.chat.dao.UserDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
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
 * 用户搜索处理器（UserSearchHandler）。
 *
 * <p>处理 {@code USER_SEARCH_REQ}，把检索下沉到数据库：</p>
 * <pre>{@code
 * { "keyword": "小明", "limit": 20 }
 * }</pre>
 *
 * <h2>为什么不能在浏览器里 filter？</h2>
 * <p>改造前页面的搜索框只能过滤「已经拉到本地的数据」：既搜不到非好友用户，
 * 也无法限制返回量，数据变大后还要把全量列表传给浏览器。现在改为服务端
 * {@code LIKE} 查询（{@link UserDao#search}），命中 {@code idx_nickname} 索引，
 * 并强制条数上限。</p>
 *
 * <p>返回结果会标注 {@code isFriend}，前端据此决定按钮显示「发消息」还是
 * 「加好友」，避免用户在已有的好友上重复发起申请。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.USER_SEARCH_REQ)
public class UserSearchHandler implements MessageProcessor {

    /** 默认与最大返回条数。 */
    private static final int DEFAULT_LIMIT = 20;

    private static final int MAX_LIMIT = 100;

    private final UserDao userDao = new UserDao();

    private final FriendDao friendDao = new FriendDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.USER_SEARCH_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String keyword = Json.readString(request, "keyword", null);
        if (keyword == null || keyword.trim().isEmpty()) {
            Reply.failure(context, MessageType.USER_SEARCH_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "请输入搜索关键字");
            return;
        }
        Long limitRaw = Json.readLong(request, "limit", null);
        int limit = limitRaw == null || limitRaw < 1 ? DEFAULT_LIMIT : (int) Math.min(limitRaw, MAX_LIMIT);
        keyword = com.chat.util.Validator.singleLine(keyword, 50, "搜索内容", true);

        List<User> users = userDao.search(keyword.trim(), limit);
        java.util.Set<String> known = friendDao.knownAmong(me, users);
        JsonArray array = new JsonArray();
        for (User user : users) {
            JsonObject item = new JsonObject();
            item.addProperty("qqId", user.getQqId());
            item.addProperty("nickname", user.getNickname());
            item.addProperty("signature", user.getSignature());
            item.addProperty("avatarUrl", user.getAvatarUrl());
            item.addProperty("isSelf", me.equals(user.getQqId()));
            item.addProperty("isFriend", known.contains(user.getQqId()));
            item.addProperty("online", sessionManager.isOnline(user.getQqId()));
            array.add(item);
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("keyword", keyword.trim());
        payload.add("users", array);
        Reply.success(context, MessageType.USER_SEARCH_RESP, me, payload);
    }
}

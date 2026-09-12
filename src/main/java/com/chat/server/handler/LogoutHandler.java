package com.chat.server.handler;

import com.chat.dao.UserDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.PresenceNotifier;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonObject;

import java.util.logging.Logger;

/**
 * 注销处理器（LogoutHandler）。
 *
 * <p>改造前客户端<b>根本没有登出通道</b>：关闭页面只是断开 TCP，服务端虽然会
 * 清理内存会话，但 {@code users.status} 仍停留在旧值，而且此前签发的登录令牌
 * 依然有效——即使用户点了「退出」，令牌仍可被用来重新登录。</p>
 *
 * <p>本处理器完成三件事，缺一不可：</p>
 * <ol>
 *     <li>注销内存会话（离线状态立刻对好友生效）；</li>
 *     <li>把 {@code users.status} 写回离线，使数据库状态与内存一致；</li>
 *     <li><b>作废该用户的全部登录令牌</b>——这是安全关键点，否则「退出登录」
 *         只是心理安慰，泄露的令牌依旧能用。</li>
 * </ol>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.LOGOUT_REQ)
public class LogoutHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(LogoutHandler.class.getName());

    private final UserDao userDao = new UserDao();

    private final com.chat.dao.UserTokenDao userTokenDao = new com.chat.dao.UserTokenDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String userId = context.getCurrentUserId();
        if (userId == null) {
            Reply.failure(context, MessageType.LOGOUT_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        // 处理顺序对本接口语义至关重要：
        //   先做安全清理 → 再回执 → 最后关闭连接。
        //
        // 1) 先清理：令牌作废与状态归零必须在「告诉客户端已登出」之前完成。
        //    否则客户端收到成功回执后仍能用旧令牌登录（存在有效窗口），
        //    「退出登录」就变成了心理安慰。
        userDao.updateStatus(userId, User.STATUS_OFFLINE);
        int revoked = userTokenDao.deleteByUser(userId);
        LOGGER.info("用户登出: " + userId + "，已作废令牌 " + revoked + " 个");

        // 2) 再回执：此时清理已完成，客户端可以安全地丢弃本地令牌。
        JsonObject payload = new JsonObject();
        payload.addProperty("revokedTokens", revoked);
        Reply.success(context, MessageType.LOGOUT_RESP, null, payload);

        // 3) 清理连接上下文中的身份，避免同一连接继续以已登出身份发消息
        context.setCurrentUserId(null);
        context.setNickname(null);

        // 4) 最后注销内存会话（内部会关闭底层连接）。
        //    必须在回执之后，否则响应会因为连接已关闭而丢失。
        sessionManager.removeSession(userId);

        // 5) 通知在线好友「我下线了」
        PresenceNotifier.notifyFriendsOffline(userId);
    }
}

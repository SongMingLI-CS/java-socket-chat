package com.chat.server.handler;

import com.chat.config.ProjectConfig;
import com.chat.dao.UserDao;
import com.chat.dao.UserTokenDao;
import com.chat.entity.User;
import com.chat.entity.UserToken;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.PresenceNotifier;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.chat.util.PasswordUtil;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import com.google.gson.JsonObject;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.logging.Logger;

/**
 * 登录请求处理器（LoginHandler）。
 *
 * <p>标注 {@code @MessageHandler(type = MessageType.LOGIN_REQ)}，负责处理客户端登录。
 * 业务链路：客户端发送 {@code LOGIN_REQ}（账号密码或令牌放入 {@code content} 的 JSON）
 * → 本处理器校验 → 注册会话并回填 {@link ChannelContext} → 返回 {@code LOGIN_RESP}。</p>
 *
 * <h2>改造点</h2>
 * <ol>
 *     <li><b>支持令牌免密登录</b>：{@code content} 可只带 {@code token}，
 *         服务端查 {@code user_tokens} 校验有效期并滑动续期，客户端无需长期保存口令；</li>
 *     <li><b>同步在线状态</b>：登录成功后把 {@code users.status} 置为在线，
 *         让数据库中的状态列从此可信（改造前该列永远是默认值 0）；</li>
 *     <li><b>参数校验</b>：账号格式与口令长度在查库前先校验，避免无效查询；</li>
 *     <li><b>返回完整资料</b>：昵称、签名、头像、心跳间隔一并下发，
 *         前端首次渲染不需要额外往返。</li>
 * </ol>
 *
 * <h2>为什么登录时不再推送历史未读消息？</h2>
 * <p>未读状态已由 {@code messages.is_read} 持久化，客户端登录后会主动请求
 * {@code CONVERSATION_LIST_REQ}（带未读计数），打开会话时再请求
 * {@code CHAT_HISTORY_REQ}。若登录时再「推一次」，客户端每次重连都会重复渲染
 * 同一条消息；以「拉」代替「推」后，重复窗口自然消失。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
@MessageHandler(type = MessageType.LOGIN_REQ)
public class LoginHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(LoginHandler.class.getName());

    /** 安全随机数源，用于生成登录令牌。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserDao userDao = new UserDao();

    private final UserTokenDao userTokenDao = new UserTokenDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            LOGGER.warning("登录处理：无法获取当前连接上下文，忽略");
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        if (request == null) {
            Reply.failure(context, MessageType.LOGIN_RESP, null, ErrorCode.INVALID_REQUEST, "请求格式错误");
            return;
        }

        String token = Json.readString(request, "token", null);
        User user;
        String failureMessage = null;
        if (token != null && !token.trim().isEmpty()) {
            TokenResult result = loginByToken(token.trim());
            user = result.user;
            failureMessage = result.message;
        } else {
            user = loginByPassword(context, request);
            if (user == null) {
                // loginByPassword 已自行回复错误
                return;
            }
        }

        if (user == null) {
            Reply.failure(context, MessageType.LOGIN_RESP, null, ErrorCode.UNAUTHENTICATED,
                    failureMessage != null ? failureMessage : "登录失败");
            return;
        }

        // 认证通过：回填连接上下文 + 注册会话 + 同步数据库在线状态
        context.setCurrentUserId(user.getQqId());
        context.setNickname(user.getNickname());
        sessionManager.addSession(user.getQqId(), context.getSession());
        userDao.updateStatus(user.getQqId(), User.STATUS_ONLINE);

        JsonObject payload = new JsonObject();
        payload.addProperty("qqId", user.getQqId());
        payload.addProperty("nickname", user.getNickname());
        payload.addProperty("signature", user.getSignature());
        payload.addProperty("avatarUrl", user.getAvatarUrl());
        payload.addProperty("token", issueToken(user.getQqId()));
        payload.addProperty("heartbeatIntervalSeconds", ProjectConfig.heartbeatIntervalSeconds());
        payload.addProperty("serverTime", System.currentTimeMillis());
        Reply.success(context, MessageType.LOGIN_RESP, user.getQqId(), payload);

        LOGGER.info("用户登录成功: " + user.getQqId());

        // 向该用户的在线好友广播上线状态（STATUS_NOTIFY）
        PresenceNotifier.notifyFriendsOnline(user.getQqId(), user.getNickname());
    }

    /**
     * 账号口令登录；失败时直接回复错误并返回 {@code null}。
     *
     * @param context 连接上下文
     * @param request 请求载荷
     * @return 校验通过的用户；失败返回 {@code null}
     */
    private User loginByPassword(ChannelContext context, JsonObject request) {
        String username;
        String password;
        try {
            username = Validator.requireQqId(Json.readString(request, "username", null));
            password = Validator.requireText(Json.readString(request, "password", null), "密码");
        } catch (ValidationException e) {
            Reply.failure(context, MessageType.LOGIN_RESP, null, e.getErrorCode(), e.getMessage());
            return null;
        }
        User user = userDao.findByQqId(username);
        if (user == null) {
            Reply.failure(context, MessageType.LOGIN_RESP, username, ErrorCode.NOT_FOUND, "账号不存在");
            return null;
        }
        if (!PasswordUtil.verify(password, user.getPassword())) {
            Reply.failure(context, MessageType.LOGIN_RESP, username, ErrorCode.UNAUTHENTICATED, "密码错误");
            return null;
        }
        return user;
    }

    /**
     * 令牌登录：校验存在性与有效期，命中则滑动续期。
     *
     * @param token 令牌字符串
     * @return 登录结果（成功时 {@code user} 非空）
     */
    private TokenResult loginByToken(String token) {
        UserToken entity = userTokenDao.findByToken(token);
        if (entity == null) {
            return new TokenResult(null, "登录状态已失效，请重新登录");
        }
        if (entity.isExpired()) {
            // 过期令牌立即清理，避免表里堆积无效数据
            userTokenDao.deleteByToken(token);
            return new TokenResult(null, "登录状态已过期，请重新登录");
        }
        User user = userDao.findByQqId(entity.getQqId());
        if (user == null) {
            return new TokenResult(null, "账号不存在");
        }
        // 滑动续期：活跃用户不会被动掉线
        userTokenDao.touch(token, LocalDateTime.now().plusHours(ProjectConfig.tokenTtlHours()));
        return new TokenResult(user, null);
    }

    /**
     * 生成并保存一个新的登录令牌。
     *
     * @param qqId 用户 QQ 号
     * @return 令牌字符串；保存失败时返回 {@code null}
     */
    private String issueToken(String qqId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        String token = sb.toString();
        UserToken entity = new UserToken(token, qqId,
                LocalDateTime.now().plusHours(ProjectConfig.tokenTtlHours()));
        return userTokenDao.save(entity) ? token : null;
    }

    /**
     * 令牌登录结果载体。
     */
    private static final class TokenResult {

        private final User user;
        private final String message;

        TokenResult(User user, String message) {
            this.user = user;
            this.message = message;
        }
    }
}

package com.chat.server.handler;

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
import com.chat.util.PasswordUtil;
import com.chat.util.ValidationException;
import com.chat.util.Validator;
import com.google.gson.JsonObject;

import java.util.logging.Logger;

/**
 * 注册请求处理器（RegisterHandler）。
 *
 * <p>标注 {@code @MessageHandler(type = MessageType.REGISTER_REQ)}，负责处理用户注册。
 * 业务链路：客户端发送 {@code REGISTER_REQ}（账号/密码/昵称放入 {@code content} 的 JSON）
 * → 校验参数与账号唯一性 → 密码使用带盐 PBKDF2 后写入 {@code users} 表 → 返回 {@code REGISTER_RESP}。</p>
 *
 * <h2>改造点</h2>
 * <ul>
 *     <li>账号格式、密码长度、昵称长度全部走 {@link Validator}，非法输入在查库前就被拒绝；</li>
 *     <li>唯一性校验从「先 exists 再 insert」改为「insert 并捕获唯一键冲突」的兜底写法，
 *         同时保留前置 exists 以给出友好提示，从而消除并发注册同名账号的竞态窗口；</li>
 *     <li>响应改用统一错误码（{@link ErrorCode}），前端可据此区分「参数错误」与「服务异常」。</li>
 * </ul>
 *
 * <p><b>注意：</b>注册成功后<b>不会</b>自动登录——客户端必须再发一次
 * {@code LOGIN_REQ}。这样「注册」与「建立会话」两件事职责清晰，
 * 也避免了注册接口被用来绕过登录流程探测账号是否存在。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
@MessageHandler(type = MessageType.REGISTER_REQ)
public class RegisterHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(RegisterHandler.class.getName());

    private final UserDao userDao = new UserDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            LOGGER.warning("注册处理：无法获取当前连接上下文，忽略");
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String qqId;
        String password;
        String nickname;
        try {
            qqId = Validator.requireQqId(Json.readString(request, "qqId", null));
            password = Validator.requirePassword(Json.readString(request, "password", null));
            nickname = Validator.singleLine(Json.readString(request, "nickname", null),
                    Validator.MAX_NICKNAME_LENGTH, "昵称", true);
        } catch (ValidationException e) {
            Reply.failure(context, MessageType.REGISTER_RESP, null, e.getErrorCode(), e.getMessage());
            return;
        }

        // 前置提示性校验：让绝大多数重复注册得到友好文案
        if (!com.chat.server.AuthBudget.enter(context, qqId, true)) {
            Reply.failure(context, MessageType.REGISTER_RESP, null, ErrorCode.RATE_LIMITED, null);
            return;
        }
        try {
            register(context, qqId, nickname, password);
        } finally {
            com.chat.server.AuthBudget.leave();
        }
    }

    private void register(ChannelContext context, String qqId, String nickname, String password) {
        if (userDao.exists(qqId)) {
            Reply.failure(context, MessageType.REGISTER_RESP, qqId, ErrorCode.CONFLICT, "账号已存在");
            return;
        }

        User user = new User();
        user.setQqId(qqId);
        user.setNickname(nickname);
        // 口令只以哈希形式落库，数据库中被拖库也无法直接还原明文
        user.setPassword(PasswordUtil.hash(password));
        user.setStatus(User.STATUS_OFFLINE);
        boolean saved = userDao.save(user);
        if (!saved) {
            // 走到这里既可能是并发注册撞了唯一键，也可能是数据库不可用；
            // 二次确认后才能给出准确文案，避免把「已存在」误报为「服务异常」
            boolean nowExists = userDao.exists(qqId);
            LOGGER.fine("注册未完成");
            Reply.failure(context, MessageType.REGISTER_RESP, qqId,
                    nowExists ? ErrorCode.CONFLICT : ErrorCode.SERVICE_UNAVAILABLE,
                    nowExists ? "账号已存在" : "注册失败，请稍后重试");
            return;
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("qqId", qqId);
        payload.addProperty("nickname", nickname);
        Reply.success(context, MessageType.REGISTER_RESP, qqId, payload);
        LOGGER.fine("新用户注册成功");
    }
}

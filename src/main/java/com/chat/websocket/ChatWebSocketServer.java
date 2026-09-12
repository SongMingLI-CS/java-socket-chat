package com.chat.websocket;

import com.chat.config.ProjectConfig;
import com.chat.dao.UserDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.server.ChannelContext;
import com.chat.server.PresenceNotifier;
import com.chat.server.RateLimiter;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.router.MessageRouter;
import com.chat.util.ErrorCode;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 面向浏览器的 WebSocket 接入层（ChatWebSocketServer）。
 *
 * <p>负责接收浏览器的 JSON 文本帧，反序列化为 {@link ChatMessage} 后交给
 * {@link MessageRouter} 分发，复用与 Socket 客户端完全一致的业务处理器。</p>
 *
 * <p><b>与 Socket 客户端的差异：</b>Socket 每个连接独占一个线程，可依赖
 * {@link ChannelContext} 的 ThreadLocal 绑定；WebSocket 则由库内部线程统一处理各连接，
 * 因此每次 {@code onMessage} 时手动 {@link ChannelContext#bind} / {@link ChannelContext#unbind}。</p>
 *
 * @author java-socket-chat
 * @since 1.1.0
 */
public class ChatWebSocketServer extends WebSocketServer {

    private static final Logger LOGGER = Logger.getLogger(ChatWebSocketServer.class.getName());

    /** 监听端口。 */
    private final int port;

    private final SessionManager sessionManager = SessionManager.getInstance();

    private final MessageRouter router = MessageRouter.getInstance();

    private final UserDao userDao = new UserDao();

    /**
     * 构造 WebSocket 服务器。
     *
     * @param port 监听端口
     */
    public ChatWebSocketServer(int port) {
        super(new InetSocketAddress(port));
        this.port = port;
    }

    @Override
    public void onStart() {
        LOGGER.info("WebSocket 服务器已启动，监听端口 " + port);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        if (!isOriginAllowed(handshake)) {
            LOGGER.warning("拒绝来自未授权 Origin 的连接: " + handshake.getFieldValue("Origin"));
            conn.close(1008, "origin not allowed");
            return;
        }
        WebSocketSession session = new WebSocketSession(conn);
        conn.setAttachment(session);
        RateLimiter.getInstance().tryAcquire(session.getContext());
        LOGGER.info("WebSocket 连接已建立: " + conn.getRemoteSocketAddress());
    }

    /**
     * 校验跨站 WebSocket 劫持（CSWSH）防护的 Origin 白名单。
     *
     * <p><b>判定规则（重要）：</b></p>
     * <ul>
     *     <li>白名单为空 → 不做校验（内网部署或明确关闭该防护时）；</li>
     *     <li>Origin 头<b>缺失或为空字符串</b> → <b>放行</b>。CSWSH 是一个
     *         「浏览器被诱导发起请求」的攻击面，而浏览器在发起 WebSocket 时
     *         <b>必然</b>携带 Origin；反过来，非浏览器客户端（Java / 脚本 /
     *         移动端）通常根本没有 Origin，视为空。</li>
     *     <li>Origin 非空且不在白名单 → 拒绝。</li>
     * </ul>
     *
     * <p><b>为什么必须专门处理「空 Origin」？</b>最初的实现只判断
     * {@code origin != null}，而 Java-WebSocket 这类客户端会发送一个
     * <b>空字符串</b>的 Origin 头。结果是所有非浏览器客户端（包括本项目的
     * 原生客户端与自动化测试）一连上就被服务端主动关闭，现象是
     * 「连接建立后立刻断开、发送消息报 WebsocketNotConnected」——
     * 一个纯粹由边界条件引发的严重回归。</p>
     *
     * @param handshake 客户端握手信息
     * @return 允许连接返回 {@code true}
     */
    private boolean isOriginAllowed(ClientHandshake handshake) {
        List<String> allowed = ProjectConfig.allowedOrigins();
        if (allowed.isEmpty()) {
            return true;
        }
        String origin = handshake.getFieldValue("Origin");
        if (origin == null || origin.trim().isEmpty()) {
            return true;
        }
        return allowed.contains(origin.trim());
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        WebSocketSession session = conn.getAttachment();
        if (session == null) {
            return;
        }
        ChatMessage chatMessage = JsonCodec.toChatMessage(message);
        if (chatMessage == null || chatMessage.getType() == null) {
            LOGGER.warning("收到非法 WebSocket 消息");
            // 不回显原始报文，避免把用户输入（可能含隐私或注入载荷）写进日志
            Reply.error(session.getContext(), ErrorCode.INVALID_REQUEST, "消息格式非法");
            return;
        }
        // 复用与 Socket 完全一致的 ThreadLocal 绑定方式
        ChannelContext.bind(session.getContext());
        try {
            router.route(chatMessage);
        } finally {
            ChannelContext.unbind();
        }
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        WebSocketSession session = conn.getAttachment();
        if (session != null) {
            String userId = session.getContext().getCurrentUserId();
            if (userId != null) {
                sessionManager.removeSession(userId, session);
                LOGGER.info("已注销 WebSocket 会话: " + userId);
                // 仅在该账号已无任何在线连接时才置离线并广播，避免多端互相干扰
                if (!sessionManager.isOnline(userId)) {
                    userDao.updateStatus(userId, User.STATUS_OFFLINE);
                }
                PresenceNotifier.notifyFriendsOffline(userId);
            }
            RateLimiter.getInstance().forget(session.getContext());
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        // 客户端半开连接被重置属于常态，降级为 FINE 以免刷屏；真正的服务端错误才用 WARNING
        if (ex instanceof java.io.IOException) {
            LOGGER.log(Level.FINE, "WebSocket 连接 IO 异常（多为客户端断开）", ex);
        } else {
            LOGGER.log(Level.WARNING, "WebSocket 连接异常", ex);
        }
    }
}

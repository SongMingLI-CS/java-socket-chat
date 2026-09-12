package com.chat.server;

import com.chat.protocol.ChatMessage;

import java.io.IOException;

/**
 * 连接上下文（ChannelContext）。
 *
 * <p>封装<b>单个客户端连接</b>的完整上下文：Socket、输入流、输出流，以及登录成功后
 * 才确定的用户身份（QQ 号、昵称）。它是连接「网络层」与「业务层」的桥梁——
 * 登录处理器（{@code LoginHandler}）在验证通过后，通过本对象把 QQ 号回填，
 * 并调用 {@link SessionManager#addSession} 注册会话；而外层 {@link ClientHandler}
 * 在连接断开时，又从本对象读取 QQ 号以注销会话。</p>
 *
 * <h2>与 ThreadLocal 的配合</h2>
 * <p>每个连接由线程池中的一个线程专职处理，因此本类内置一个静态 {@link ThreadLocal}，
 * 使任意业务处理器（如 {@code LoginHandler}）都能通过 {@link #current()} 拿到「当前线程
 * 正在处理的连接」的上下文，从而无需在路由参数中显式传递连接信息。</p>
 *
 * <p><b>使用约定：</b>{@link ClientHandler} 在读取消息前调用 {@link #bind} 绑定上下文，
 * 在 {@code finally} 中调用 {@link #unbind} 解绑，防止线程池线程复用时发生「串号」。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class ChannelContext {

    /** 绑定到当前线程的连接上下文（每连接一个处理线程）。 */
    private static final ThreadLocal<ChannelContext> CURRENT = new ThreadLocal<>();

    /** 当前连接的传输会话（Socket 或 WebSocket）。 */
    private final Session session;

    /** 当前连接已登录的 QQ 号（登录成功后赋值，{@code null} 表示尚未登录）。 */
    private volatile String currentUserId;

    /** 当前连接用户的昵称。 */
    private volatile String nickname;

    /**
     * 构造连接上下文。
     *
     * @param session 该连接对应的传输会话
     */
    public ChannelContext(Session session) {
        this.session = session;
    }

    /**
     * 将上下文绑定到当前线程。
     *
     * @param context 连接上下文
     */
    public static void bind(ChannelContext context) {
        CURRENT.set(context);
    }

    /**
     * 获取当前线程绑定的上下文。
     *
     * @return 当前线程的连接上下文；若未绑定则返回 {@code null}
     */
    public static ChannelContext current() {
        return CURRENT.get();
    }

    /**
     * 解除当前线程的绑定（务必在 {@code finally} 中调用，防止线程池复用串号）。
     */
    public static void unbind() {
        CURRENT.remove();
    }

    public Session getSession() {
        return session;
    }

    public String getCurrentUserId() {
        return currentUserId;
    }

    public void setCurrentUserId(String currentUserId) {
        this.currentUserId = currentUserId;
    }

    public String getNickname() {
        return nickname;
    }

    public void setNickname(String nickname) {
        this.nickname = nickname;
    }

    /**
     * 判断当前连接是否已完成登录。
     *
     * @return 已登录返回 {@code true}
     */
    public boolean isLoggedIn() {
        return currentUserId != null;
    }

    /**
     * 通过当前连接向客户端发送一条消息。
     *
     * <p>{@link ObjectOutputStream} 非线程安全，故对输出流加锁后写出。</p>
     *
     * @param message 待发送的消息
     * @throws IOException 写出失败时抛出
     */
    public void send(ChatMessage message) throws IOException {
        session.send(message);
    }
}

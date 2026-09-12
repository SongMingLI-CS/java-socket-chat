package com.chat.server;

import com.chat.config.ProjectConfig;
import com.chat.dao.UserDao;
import com.chat.entity.User;
import com.chat.protocol.ChatMessage;
import com.chat.server.router.MessageRouter;

import java.io.EOFException;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 客户端连接处理器（ClientHandler）。
 *
 * <p>由 {@link ServerMain} 的线程池调度执行，负责<b>单个客户端连接</b>的完整生命周期：
 * 建立对象流 → 循环读取消息 → 交给 {@link MessageRouter} 分发 → 连接断开时清理会话。</p>
 *
 * <h2>对象流创建顺序（重要）</h2>
 * <p>Java 的对象流在构造时会向对端写入/读取流头，因此<b>必须先创建
 * {@link ObjectOutputStream} 并立即 {@code flush()}，再创建 {@link ObjectInputStream}</b>，
 * 否则两端会同时阻塞在读取对方流头上，导致连接卡死。</p>
 *
 * <h2>改造点：空闲连接回收</h2>
 * <p>改造前本类在 {@code readObject()} 上<b>无限期阻塞</b>且 socket 没有读超时。
 * 配合固定 50 线程的线程池，只要有 50 个「连上却不发消息」的连接（无论是故障客户端
 * 还是恶意占位），线程池就会被彻底占满——之后所有新连接都在队列里排队，
 * 整个服务等于不可用（典型的低速拒绝服务）。</p>
 *
 * <p>现在设置 {@code SO_TIMEOUT}：若在 {@code chat.server.socket.readTimeoutSeconds}
 * 内没有收到任何数据（心跳也是数据），就判定为死连接并主动释放线程。
 * 正常客户端每 {@code chat.server.heartbeatIntervalSeconds} 秒发一次心跳，
 * 远小于超时阈值，因此不会误伤。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class ClientHandler implements Runnable {

    private static final Logger LOGGER = Logger.getLogger(ClientHandler.class.getName());

    /** 当前连接对应的 Socket。 */
    private final Socket socket;

    private final SessionManager sessionManager;

    private final MessageRouter router;

    private final UserDao userDao = new UserDao();

    /**
     * 构造连接处理器。
     *
     * @param socket 已接受的客户端 Socket
     */
    public ClientHandler(Socket socket) {
        this.socket = socket;
        this.sessionManager = SessionManager.getInstance();
        this.router = MessageRouter.getInstance();
    }

    @Override
    public void run() {
        ObjectOutputStream out = null;
        ObjectInputStream in = null;
        SocketSession session = null;
        ChannelContext context = null;
        try {
            // 关键：先创建输出流并立即 flush（写出流头），再创建输入流，防止两端互相阻塞
            out = new ObjectOutputStream(socket.getOutputStream());
            out.flush();
            in = new ObjectInputStream(socket.getInputStream());
            session = new SocketSession(out);

            // 空闲连接回收：超过阈值没有任何数据即判定掉线
            int readTimeoutSeconds = ProjectConfig.socketReadTimeoutSeconds();
            if (readTimeoutSeconds > 0) {
                socket.setSoTimeout(readTimeoutSeconds * 1000);
            }

            // 绑定连接上下文到当前线程，供业务处理器（如登录）读取/回填
            context = new ChannelContext(session);
            ChannelContext.bind(context);

            LOGGER.info("客户端已连接: " + socket.getRemoteSocketAddress());

            // 循环读取消息并分发
            while (true) {
                ChatMessage message = (ChatMessage) in.readObject();
                router.route(message);
            }
        } catch (SocketTimeoutException e) {
            LOGGER.info("连接读空闲超时，主动释放: " + socket.getRemoteSocketAddress());
        } catch (EOFException | SocketException e) {
            // 客户端正常/异常断开连接（readObject 读到流末尾抛 EOFException）
            LOGGER.info("客户端断开: " + socket.getRemoteSocketAddress());
        } catch (IOException | ClassNotFoundException e) {
            LOGGER.log(Level.WARNING, "处理客户端消息异常", e);
        } catch (RuntimeException e) {
            // 兜底：任何未预期异常都不能让线程带着脏状态回到线程池
            LOGGER.log(Level.SEVERE, "连接处理发生未预期异常", e);
        } finally {
            cleanup(context, session);
            closeQuietly(in, out);
        }
    }

    /**
     * 连接结束时的清理：注销会话、复位在线状态、广播下线、释放限流计数。
     *
     * @param context 连接上下文（可为 {@code null}）
     * @param session 传输会话（可为 {@code null}）
     */
    private void cleanup(ChannelContext context, SocketSession session) {
        ChannelContext bound = context != null ? context : ChannelContext.current();
        if (bound != null && bound.getCurrentUserId() != null) {
            String userId = bound.getCurrentUserId();
            sessionManager.removeSession(userId, session);
            LOGGER.info("已注销会话: " + userId);
            // 仅当该账号已无任何在线连接时才把状态写成离线，避免多端登录互相干扰
            if (!sessionManager.isOnline(userId)) {
                userDao.updateStatus(userId, User.STATUS_OFFLINE);
            }
            // 广播下线（内部会校验该账号是否仍有其他在线连接）
            PresenceNotifier.notifyFriendsOffline(userId);
        }
        // 解除线程绑定，防止线程池复用串号
        ChannelContext.unbind();
        // 释放限流计数，避免长跑后计数表无限增长
        RateLimiter.getInstance().forget(bound);
    }

    /**
     * 静默关闭输入流、输出流与 Socket（三者关闭均可能抛出异常，逐一忽略）。
     *
     * @param in  输入流
     * @param out 输出流
     */
    private void closeQuietly(ObjectInputStream in, ObjectOutputStream out) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // ignore
        }
        try {
            if (out != null) {
                out.close();
            }
        } catch (IOException ignored) {
            // ignore
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}

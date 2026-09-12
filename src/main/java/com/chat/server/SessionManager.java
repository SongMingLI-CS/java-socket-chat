package com.chat.server;

import com.chat.protocol.ChatMessage;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话管理器（SessionManager，线程安全单例）。
 *
 * <p>维护「QQ 号 → 网络输出流」的映射，是服务端转发消息、广播通知、判断在线状态的
 * 核心组件。所有客户端在成功登录后都会调用 {@link #addSession} 注册一条会话，
 * 断开连接时调用 {@link #removeSession} 注销。</p>
 *
 * <h2>为什么存 {@link ObjectOutputStream} 而不是 {@link java.net.Socket}？</h2>
 * <p>转发消息的本质是「向目标连接写入一个 {@link ChatMessage} 对象」。若只保存
 * {@code Socket}，每次转发都需要重新包装输出流；而 {@code ObjectOutputStream} 的
 * 构造会写入流头，每连接<b>只能创建一次</b>并复用。因此直接缓存输出流，转发时直接
 * {@code writeObject} 即可，既高效又避免了重复创建流导致的协议错乱。</p>
 *
 * <h2>线程安全说明</h2>
 * <ul>
 *     <li>{@link ConcurrentHashMap} 保证了映射本身的并发读写安全；</li>
 *     <li>{@link ObjectOutputStream} 本身<b>不是线程安全</b>的，多个线程并发写入会
 *         破坏其内部引用表。因此 {@link #sendToUser} 在写入前对目标输出流执行
 *         {@code synchronized(out)}，确保同一连接的消息串行写出。</li>
 * </ul>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public final class SessionManager {

    /** 单例实例（饿汉式，天然线程安全）。 */
    private static final SessionManager INSTANCE = new SessionManager();

    /** QQ 号 → 该用户当前连接的输出流。 */
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    /** 私有构造器，禁止外部实例化。 */
    private SessionManager() {
    }

    /**
     * 获取会话管理器单例。
     *
     * @return 全局唯一的 SessionManager 实例
     */
    public static SessionManager getInstance() {
        return INSTANCE;
    }

    /**
     * 注册一条会话（用户登录成功后调用）。
     *
     * @param qqId 用户 QQ 号
     * @param out  该连接对应的输出流（应为每连接唯一、已创建好的 ObjectOutputStream）
     */
    public void addSession(String qqId, Session session) {
        if (qqId == null || session == null) {
            throw new IllegalArgumentException("qqId 与会话均不能为 null");
        }
        Session previous = sessions.put(qqId, session);
        if (previous != null && previous != session) {
            // 重复登录：关闭旧连接（踢下线），防止旧连接与新连接会话错乱
            closeQuietly(previous);
        }
    }

    /**
     * 获取指定用户的输出流。
     *
     * @param qqId 用户 QQ 号
     * @return 该用户连接的输出流；若不在线则返回 {@code null}
     */
    public Session getSession(String qqId) {
        return sessions.get(qqId);
    }

    /**
     * 注销一条会话并关闭其输出流（用户断开连接时调用）。
     *
     * <p><b>注意：</b>此方法会无条件移除映射。若存在「同一账号重复登录」场景，
     * 请优先使用 {@link #removeSession(String, ObjectOutputStream)} 条件移除，
     * 以避免旧连接误删新连接的会话。</p>
     *
     * @param qqId 用户 QQ 号
     */
    public void removeSession(String qqId) {
        Session session = sessions.remove(qqId);
        closeQuietly(session);
    }

    /**
     * 条件注销会话：仅当当前映射的值与 {@code out} 相同才移除并关闭。
     *
     * <p>用于「同一账号多连接」场景——旧连接断开时，只有其映射值仍是自己的输出流
     * 才会被移除，从而避免误删新连接注册的会话。</p>
     *
     * @param qqId 用户 QQ 号
     * @param out  该连接的输出流（用于校验会话归属）
     */
    public void removeSession(String qqId, Session session) {
        if (qqId == null || session == null) {
            return;
        }
        if (sessions.remove(qqId, session)) {
            closeQuietly(session);
        }
    }

    /**
     * 静默关闭输出流。
     */
    private void closeQuietly(Session session) {
        if (session != null) {
            session.close();
        }
    }

    /**
     * 判断指定用户当前是否在线。
     *
     * @param qqId 用户 QQ 号
     * @return 在线返回 {@code true}，否则 {@code false}
     */
    public boolean isOnline(String qqId) {
        return qqId != null && sessions.containsKey(qqId);
    }

    /**
     * 获取当前在线人数。
     *
     * @return 在线用户总数
     */
    public int getOnlineCount() {
        return sessions.size();
    }

    /**
     * 获取当前所有在线用户的 QQ 号集合。
     *
     * @return 在线用户 QQ 号集合（仅用于遍历，请勿修改）
     */
    public Set<String> getOnlineUsers() {
        return sessions.keySet();
    }

    /**
     * 向指定用户发送一条消息。
     *
     * <p>若目标用户在线，则对目标输出流加锁后写出并 flush；
     * 若发送过程中发生 IO 异常（连接已断开），则自动注销该会话。</p>
     *
     * @param qqId    目标用户 QQ 号
     * @param message 待发送的消息
     * @return 发送成功返回 {@code true}；目标不在线或发送失败返回 {@code false}
     */
    public boolean sendToUser(String qqId, ChatMessage message) {
        if (qqId == null || message == null) {
            return false;
        }
        Session session = sessions.get(qqId);
        if (session == null) {
            return false;
        }
        try {
            session.send(message);
            return true;
        } catch (IOException e) {
            // 写出失败说明连接已断开，条件清理会话（防止误删同账号新连接）
            removeSession(qqId, session);
            return false;
        }
    }

    /**
     * 向所有在线用户广播一条消息（如系统通知、上线提醒等）。
     *
     * @param message 待广播的消息
     */
    public void broadcast(ChatMessage message) {
        for (String qqId : sessions.keySet()) {
            sendToUser(qqId, message);
        }
    }
}

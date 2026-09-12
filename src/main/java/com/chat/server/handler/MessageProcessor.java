package com.chat.server.handler;

import com.chat.protocol.ChatMessage;
import com.chat.server.SessionManager;

/**
 * 消息处理器接口（MessageProcessor）。
 *
 * <p>所有业务处理器（私聊、群聊、登录、心跳等）都应实现本接口，并配合
 * {@link com.chat.server.annotation.MessageHandler @MessageHandler} 注解声明其处理的消息类型。
 * 服务端 {@link com.chat.server.router.MessageRouter} 会根据消息类型反射找到对应的
 * 实现类并调用 {@link #handle(ChatMessage, SessionManager)} 完成业务处理。</p>
 *
 * <p><b>命名说明：</b>本接口最初命名为 {@code MessageHandler}，与注解
 * {@code @MessageHandler}（位于 {@code com.chat.server.annotation} 包）同名，导致
 * 实现类同时 import 两者时产生歧义。现将接口更名为 {@code MessageProcessor}，
 * 注解保持 {@code @MessageHandler} 不变，从根源上消除同名混淆。</p>
 *
 * <h2>实现约定</h2>
 * <ol>
 *     <li>实现类必须提供<b>公共无参构造器</b>（供反射实例化）；</li>
 *     <li>处理器应保持<b>无状态</b>（可被并发调用），共享数据通过
 *         {@link SessionManager} 或数据库访问；</li>
 *     <li>处理器内部不应做长耗时阻塞，必要时应提交到线程池异步执行。</li>
 * </ol>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public interface MessageProcessor {

    /**
     * 处理一条具体消息。
     *
     * @param message        接收到的消息对象
     * @param sessionManager 会话管理器，用于转发消息、判断在线状态等
     */
    void handle(ChatMessage message, SessionManager sessionManager);
}

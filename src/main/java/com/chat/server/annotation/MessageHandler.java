package com.chat.server.annotation;

import com.chat.protocol.MessageType;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 消息处理器标记注解（@MessageHandler）。
 *
 * <p>用于在<b>处理器类</b>上声明其负责处理的消息类型。服务端启动时，
 * {@link com.chat.server.router.MessageRouter} 会通过反射扫描带有本注解的类，
 * 读取 {@link #type()} 的值并注册到「消息类型 → 处理器」的映射中；此后每收到一条
 * {@link com.chat.protocol.ChatMessage}，路由中心即可根据 {@code msg.getType()}
 * 自动分发到对应的处理器，而无需编写 if-else / switch 分支。</p>
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * @MessageHandler(type = MessageType.PRIVATE_CHAT)
 * public class PrivateChatHandler implements MessageHandler {
 *     public void handle(ChatMessage msg, SessionManager sm) { ... }
 * }
 * }</pre>
 *
 * <p><b>约定：</b>被标记的类必须是实现了
 * {@link com.chat.server.handler.MessageHandler} 接口的<b>具体类</b>
 * （非接口、非抽象类），且必须提供公共无参构造器，以便路由中心反射实例化。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)   // 运行时保留，供反射读取
@Target(ElementType.TYPE)             // 标注在类上
public @interface MessageHandler {

    /**
     * 该处理器负责处理的消息类型。
     *
     * @return 消息类型枚举
     */
    MessageType type();
}

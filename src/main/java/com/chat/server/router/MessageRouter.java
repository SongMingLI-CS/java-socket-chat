package com.chat.server.router;

import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.RateLimiter;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.server.handler.MessageProcessor;
import com.chat.util.ClasspathResources;
import com.chat.util.ErrorCode;

import java.lang.reflect.Modifier;
import java.util.EnumMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 消息路由器（MessageRouter，线程安全单例）。
 *
 * <p>基于<b>反射 + 注解</b>实现的消息分发中心。服务端启动时调用
 * {@link #scan(String)} 扫描指定包下所有标注了
 * {@link com.chat.server.annotation.MessageHandler} 注解的处理器类，反射实例化并注册到
 * {@code MessageType → MessageHandler} 的映射中。此后，每当 Socket 接收到一条消息，
 * 只需调用 {@link #route(ChatMessage)}，路由器就会根据 {@code msg.getType()} 自动找到
 * 对应处理器并分发，彻底消除了传统方案中冗长的 if-else / switch 分支。</p>
 *
 * <h2>启动初始化示例</h2>
 * <pre>{@code
 * // 服务端启动时执行一次
 * int count = MessageRouter.getInstance().scan("com.chat.server.handler");
 * System.out.println("已注册 " + count + " 个消息处理器");
 * }</pre>
 *
 * <h2>分发示例</h2>
 * <pre>{@code
 * // 服务端收包线程中，反序列化得到 ChatMessage 后直接调用：
 * MessageRouter.getInstance().route(message);
 * }</pre>
 *
 * <p>通过 ClasspathResources 扫描解包目录与可执行 JAR，启动阶段核实处理器集合。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public final class MessageRouter {

    private static final Logger LOGGER = Logger.getLogger(MessageRouter.class.getName());

    /** 单例实例（饿汉式）。 */
    private static final MessageRouter INSTANCE = new MessageRouter();

    /**
     * 消息类型 → 处理器 的映射。
     * 使用 {@link EnumMap}：key 为枚举类型，内部以数组实现，比 HashMap 更高效。
     * 注册只发生在启动阶段（{@link #scan}），运行期仅做只读查询，故无需并发容器。
     */
    private final Map<MessageType, MessageProcessor> handlers = new EnumMap<>(MessageType.class);

    /** 私有构造器，禁止外部实例化。 */
    private MessageRouter() {
    }

    /**
     * 获取消息路由器单例。
     *
     * @return 全局唯一的 MessageRouter 实例
     */
    public static MessageRouter getInstance() {
        return INSTANCE;
    }

    /**
     * 启动时注册处理器，同一类型不允许不同实现。
     *
     * @param type    消息类型
     * @param handler 处理器实例
     */
    public synchronized void register(MessageType type, MessageProcessor handler) {
        if (type == null || handler == null) {
            throw new IllegalArgumentException("type 与 handler 均不能为 null");
        }
        MessageProcessor previous = handlers.putIfAbsent(type, handler);
        if (previous != null && previous.getClass() != handler.getClass()) {
            throw new IllegalStateException("Duplicate handler for " + type);
        }
    }

    /**
     * 扫描指定包，注册所有标注了
     * {@link com.chat.server.annotation.MessageHandler} 注解的处理器类。
     *
     * <p>扫描规则：</p>
     * <ul>
     *     <li>递归遍历包及其子包下的所有 {@code .class}；</li>
     *     <li>仅注册实现了 {@link MessageProcessor} 接口、非接口、非抽象类、
     *         且带 {@code @MessageHandler} 注解的类；</li>
     *     <li>通过公共无参构造器反射实例化。</li>
     * </ul>
     *
     * <p><b>改造点：</b>扫描委托给 {@link ClasspathResources}，因此
     * {@code java -jar} 部署（classpath 为 {@code jar:} 协议）时同样可以正确找到
     * 处理器。改造前遇到 jar 协议只打一条警告就跳过，结果是——<b>打包发布后
     * 一个处理器都不会注册，任何消息都会回「未找到处理器」</b>，
     * 属于只在开发环境能跑、一上线就全哑的严重缺陷。</p>
     *
     * @param basePackage 待扫描的基础包名，如 {@code "com.chat.server.handler"}
     * @return 本次成功注册的处理器数量
     */
    public synchronized int scan(String basePackage) {
        if (basePackage == null || basePackage.trim().isEmpty()) {
            throw new IllegalArgumentException("待扫描包名不能为空");
        }
        int registered = 0;
        for (String className : ClasspathResources.listClassNames(basePackage)) {
            registered += registerIfHandler(className);
        }
        if (registered == 0) {
            LOGGER.warning("包 [" + basePackage + "] 未注册到任何处理器，请检查 classpath 与注解配置");
        }
        LOGGER.info("包 [" + basePackage + "] 扫描完成，共注册 " + registered + " 个消息处理器");
        return registered;
    }

    /**
     * 加载指定类名，若其是合法的处理器（带 @MessageHandler 注解）则实例化并注册。
     *
     * @param className 全限定类名
     * @return 1 表示成功注册，0 表示跳过（非处理器类）
     */
    private int registerIfHandler(String className) {
        try {
            ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
            Class<?> clazz = classLoader.loadClass(className);
            // 过滤：必须实现 MessageProcessor 接口，且是具体类（非接口、非抽象）
            if (!MessageProcessor.class.isAssignableFrom(clazz)
                    || clazz.isInterface()
                    || Modifier.isAbstract(clazz.getModifiers())) {
                return 0;
            }
            // 读取 @MessageHandler 注解（位于 annotation 包，已 import）
            MessageHandler annotation = clazz.getAnnotation(MessageHandler.class);
            if (annotation == null) {
                return 0;
            }
            MessageProcessor handler = (MessageProcessor) clazz.getDeclaredConstructor().newInstance();
            register(annotation.type(), handler);
            return 1;
        } catch (IllegalStateException conflict) {
            throw conflict;
        } catch (Exception e) {
            // 类加载或实例化失败（如内部类、无无参构造），跳过并记录
            LOGGER.log(Level.WARNING, "跳过无法实例化的处理器: " + className, e);
            return 0;
        }
    }

    /**
     * 路由分发：根据消息类型将消息分发给对应的处理器。
     *
     * @param message 接收到的消息对象
     * @return 成功找到处理器并完成分发返回 {@code true}；
     *         若被限流、未登录、类型非法或未注册处理器，返回 {@code false}
     */
    public boolean route(ChatMessage message) {
        ChannelContext c = ChannelContext.current();
        if (c == null || message == null || message.getType() == null) return false;
        synchronized (c.requestLock) {
            if (c.isClosed()) return false;
            String tag = message.getClientMsgId();
            c.setRequestTag(tag != null && tag.length() <= 64 ? tag : null);
            try {
                if (!RateLimiter.getInstance().tryAcquire(c)) {
                    Reply.error(c, ErrorCode.RATE_LIMITED, null);
                    return false;
                }
                SessionManager manager = SessionManager.getInstance();
                if (!isPublicType(message.getType()) && !manager.current(c)) {
                    Reply.error(c, ErrorCode.UNAUTHENTICATED, null);
                    return false;
                }
                MessageProcessor handler = handlers.get(message.getType());
                if (handler == null) {
                    Reply.error(c, ErrorCode.INVALID_REQUEST, "不支持的消息类型");
                    return false;
                }
                handler.handle(message, manager);
                return true;
            } catch (com.chat.util.ValidationException e) {
                Reply.error(c, e.getErrorCode(), e.getMessage());
            } catch (com.chat.db.Store.Unavailable e) {
                Reply.error(c, ErrorCode.SERVICE_UNAVAILABLE,
                        e.uncertain ? "提交结果待核实，请查询原操作" : "服务暂不可用，请稍后重试");
            } catch (IllegalArgumentException | UnsupportedOperationException e) {
                Reply.error(c, ErrorCode.INVALID_REQUEST, null);
            } catch (Exception e) {
                LOGGER.warning("Handler failed: " + message.getType() + " " + e.getClass().getSimpleName());
                Reply.error(c, ErrorCode.INTERNAL_ERROR, null);
            } finally {
                c.setRequestTag(null);
            }
        }
        return false;
    }

    public synchronized void requireHandlers() {
        for (MessageType type : MessageType.values()) {
            if ((type.name().endsWith("_REQ") || type == MessageType.HEARTBEAT
                    || type == MessageType.FRIEND_REQ_CREATE || type == MessageType.FRIEND_REQ_LIST || type == MessageType.FRIEND_REQ_HANDLE
                    || type == MessageType.PRIVATE_CHAT || type == MessageType.GROUP_CHAT)
                    && !handlers.containsKey(type)) {
                throw new IllegalStateException("Missing handler: " + type);
            }
        }
    }

    /**
     * 判断某个消息类型是否允许在未登录状态下发送。
     *
     * <p>仅注册、登录与心跳属于「建立会话所必需」的白名单；其余类型
     * （发消息、改资料、搜索用户、好友与群操作等）一律要求已认证。</p>
     *
     * @param type 消息类型
     * @return 允许匿名发送返回 {@code true}
     */
    private boolean isPublicType(MessageType type) {
        return type == MessageType.REGISTER_REQ
                || type == MessageType.LOGIN_REQ
                || type == MessageType.HEARTBEAT;
    }
}

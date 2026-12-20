package com.chat.protocol;

/**
 * 消息类型枚举（MessageType）。
 *
 * <p>该枚举定义了即时通讯（IM）系统中所有在网络间传输的消息类别，
 * 是整个通信协议的核心组成部分。每一条在网络中流转的数据，最终都会被归类为
 * 以下某一种类型；接收方（服务器 / 客户端）依据 {@link ChatMessage#getType()}
 * 字段进行路由与分发处理。</p>
 *
 * <p>每个枚举常量都绑定一个<b>稳定的协议码（code）</b>，其作用如下：</p>
 * <ol>
 *     <li>在二进制 / 文本协议中作为紧凑的类型标识，降低传输开销；</li>
 *     <li>保证协议演进过程中的兼容性——即使枚举名称被重构（rename），
 *         只要协议码不变，新旧版本的客户端 / 服务器仍能相互识别；</li>
 *     <li>便于日志、监控、统计时以数字形式进行过滤与聚合。</li>
 * </ol>
 *
 * <p><b>重要约定：</b>协议码一旦对外发布，禁止修改或复用；新增消息类型时，
 * 只能追加新的、未被使用过的协议码。</p>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public enum MessageType {

    /** 注册请求：客户端 -&gt; 服务器，携带账号 / 昵称 / 口令，请求注册账号。 */
    REGISTER_REQ(90, "注册请求"),

    /** 注册响应：服务器 -&gt; 客户端，返回注册结果（成功 / 失败及原因）。 */
    REGISTER_RESP(91, "注册响应"),

    /** 登录请求：客户端 -&gt; 服务器，携带账号与口令，请求建立会话。 */
    LOGIN_REQ(100, "登录请求"),

    /** 登录响应：服务器 -&gt; 客户端，返回登录结果（成功 / 失败及原因）。 */
    LOGIN_RESP(101, "登录响应"),

    /** 私聊消息：点对点消息，{@code receiverId} 为目标用户的 QQ 号。 */
    PRIVATE_CHAT(200, "私聊消息"),

    /** 群聊消息：群组广播消息，{@code receiverId} 为目标群号。 */
    GROUP_CHAT(201, "群聊消息"),

    /** 状态变更通知：用户上线 / 下线 / 隐身等状态的广播通知。 */
    STATUS_NOTIFY(300, "状态变更通知"),

    /** 心跳包：客户端周期性发送，用于维持长连接与检测存活。 */
    HEARTBEAT(400, "心跳包"),

    /** 离线消息同步：客户端登录后请求拉取离线期间未接收的消息。 */
    OFFLINE_MSG_SYNC(500, "离线消息同步"),

    /** 添加好友请求：客户端 -&gt; 服务器，content 携带 {@code {"qqId": "目标账号"}}。 */
    FRIEND_ADD_REQ(610, "添加好友请求"),

    /** 添加好友响应：服务器 -&gt; 客户端，返回添加结果。 */
    FRIEND_ADD_RESP(611, "添加好友响应"),

    /** 删除好友请求：客户端 -&gt; 服务器，content 携带 {@code {"qqId": "目标账号"}}。 */
    FRIEND_REMOVE_REQ(612, "删除好友请求"),

    /** 删除好友响应：服务器 -&gt; 客户端，返回删除结果。 */
    FRIEND_REMOVE_RESP(613, "删除好友响应"),

    /** 好友列表请求：客户端 -&gt; 服务器，登录后拉取我的好友列表。 */
    FRIEND_LIST_REQ(620, "好友列表请求"),

    /** 好友列表响应：服务器 -&gt; 客户端，返回好友列表（含在线状态）。 */
    FRIEND_LIST_RESP(621, "好友列表响应"),

    /** 好友变更通知：服务器 -&gt; 客户端，好友关系变化（被添加/被删除）时推送，客户端应刷新列表。 */
    FRIEND_UPDATE(622, "好友变更通知"),

    /* ==================== 会话保活 ==================== */

    /** 心跳应答：服务器 -&gt; 客户端，回显服务端时间戳，用于客户端判定链路存活。 */
    HEARTBEAT_RESP(401, "心跳应答"),

    /* ==================== 会话生命周期 ==================== */

    /** 注销请求：客户端 -&gt; 服务器，请求安全登出（注销令牌、置为离线、通知好友）。 */
    LOGOUT_REQ(700, "注销请求"),

    /** 注销响应：服务器 -&gt; 客户端，返回登出结果。 */
    LOGOUT_RESP(701, "注销响应"),

    /* ==================== 聊天记录 ==================== */

    /**
     * 历史消息请求：客户端 -&gt; 服务器。
     * <p>content 为 {@code {"peerId":"10002","beforeMsgId":123,"limit":30}}，
     * {@code beforeMsgId} 为空表示取最新一页（游标分页，避免深分页扫描）。</p>
     */
    CHAT_HISTORY_REQ(710, "历史消息请求"),

    /** 历史消息响应：服务器 -&gt; 客户端，返回按时间升序的消息列表与下一页游标。 */
    CHAT_HISTORY_RESP(711, "历史消息响应"),

    /** 已读上报：客户端 -&gt; 服务器，content 为 {@code {"peerId":"10002","lastMsgId":123}}。 */
    MSG_READ_REQ(760, "已读上报"),

    /** 已读上报响应：服务器 -&gt; 客户端，返回被标记的条数。 */
    MSG_READ_RESP(761, "已读上报响应"),

    /** 消息落库回执：服务器 -&gt; 发送者，回传 {@code clientMsgId} 与数据库生成的 {@code msgId}。 */
    MSG_STATUS_REQ(763, "提交结果查询"),
    MSG_STATUS_RESP(764, "提交结果查询响应"),
    GROUP_MEMBERS_REQ(774, "查看群成员"),
    GROUP_MEMBERS_RESP(775, "群成员列表"),
    GROUP_CHANGE_REQ(776, "更新群成员"),
    GROUP_CHANGE_RESP(777, "群成员变更结果"),
    GROUP_CHANGED(778, "群成员已变更"),

    MSG_ACK(762, "消息回执"),

    /* ==================== 会话列表 ==================== */

    /** 会话列表请求：客户端 -&gt; 服务器，拉取「最近会话 + 未读数」。 */
    CONVERSATION_LIST_REQ(720, "会话列表请求"),

    /** 会话列表响应：服务器 -&gt; 客户端，按置顶与最后消息时间排序。 */
    CONVERSATION_LIST_RESP(721, "会话列表响应"),

    /** 会话状态变更请求：客户端 -&gt; 服务器，content 为 {@code {"peerId":"10002","action":"pin|unpin|hide|unhide"}}。 */
    CONV_UPDATE_REQ(722, "会话状态变更请求"),

    /** 会话状态变更响应：服务器 -&gt; 客户端。 */
    CONV_UPDATE_RESP(723, "会话状态变更响应"),

    /* ==================== 用户检索与资料 ==================== */

    /** 用户搜索请求：客户端 -&gt; 服务器，content 为 {@code {"keyword":"小明"}}，服务端 LIKE 查询。 */
    USER_SEARCH_REQ(730, "用户搜索请求"),

    /** 用户搜索响应：服务器 -&gt; 客户端，返回匹配用户（不含口令字段）。 */
    USER_SEARCH_RESP(731, "用户搜索响应"),

    /** 资料更新请求：客户端 -&gt; 服务器，content 为 {@code {"nickname":"...","signature":"...","avatarUrl":"..."}}。 */
    PROFILE_UPDATE_REQ(740, "资料更新请求"),

    /** 资料更新响应：服务器 -&gt; 客户端，返回更新后的资料。 */
    PROFILE_UPDATE_RESP(741, "资料更新响应"),

    /* ==================== 好友申请 ==================== */

    /** 好友申请：客户端 -&gt; 服务器，content 为 {@code {"qqId":"10002","message":"我是..."}}。 */
    FRIEND_REQ_CREATE(750, "好友申请"),

    /** 好友申请响应：服务器 -&gt; 客户端。 */
    FRIEND_REQ_CREATE_RESP(751, "好友申请响应"),

    /** 好友申请列表：客户端 -&gt; 服务器，拉取收到与我发出的申请。 */
    FRIEND_REQ_LIST(752, "好友申请列表"),

    /** 好友申请列表响应：服务器 -&gt; 客户端。 */
    FRIEND_REQ_LIST_RESP(753, "好友申请列表响应"),

    /** 好友申请处理：客户端 -&gt; 服务器，content 为 {@code {"requestId":12,"accept":true}}。 */
    FRIEND_REQ_HANDLE(754, "好友申请处理"),

    /** 好友申请处理响应：服务器 -&gt; 客户端。 */
    FRIEND_REQ_HANDLE_RESP(755, "好友申请处理响应"),

    /** 好友申请通知：服务器 -&gt; 客户端，实时推送给被申请方。 */
    FRIEND_REQ_NOTIFY(756, "好友申请通知"),

    /* ==================== 群聊 ==================== */

    /** 创建群请求：客户端 -&gt; 服务器，content 为 {@code {"name":"群名","members":["10002"]}}。 */
    GROUP_CREATE_REQ(770, "创建群请求"),

    /** 创建群响应：服务器 -&gt; 客户端。 */
    GROUP_CREATE_RESP(771, "创建群响应"),

    /** 群列表请求：客户端 -&gt; 服务器。 */
    GROUP_LIST_REQ(772, "群列表请求"),

    /** 群列表响应：服务器 -&gt; 客户端。 */
    GROUP_LIST_RESP(773, "群列表响应"),

    /* ==================== 通用错误 ==================== */

    /**
     * 错误帧：服务器 -&gt; 客户端。
     * <p>content 为 {@code {"code":"RATE_LIMITED","message":"操作过于频繁"}}，
     * 便于前端统一展示可读错误，而不是静默丢弃请求。</p>
     */
    ERROR(900, "错误通知");

    /** 稳定的协议码，用于紧凑传输与跨版本兼容。 */
    private final int code;

    /** 类型的中文描述，便于日志输出与问题排查。 */
    private final String description;

    /**
     * 枚举构造器。
     *
     * @param code        协议码（不可变，对外发布后禁止修改）
     * @param description 类型描述
     */
    MessageType(int code, String description) {
        this.code = code;
        this.description = description;
    }

    /**
     * 获取协议码。
     *
     * @return 协议码
     */
    public int getCode() {
        return code;
    }

    /**
     * 获取类型描述。
     *
     * @return 类型描述
     */
    public String getDescription() {
        return description;
    }

    /**
     * 根据协议码反向解析消息类型。
     *
     * @param code 协议码
     * @return 对应的消息类型；若不存在则返回 {@code null}
     */
    public static MessageType fromCode(int code) {
        for (MessageType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        return null;
    }

    /**
     * 根据枚举名称（忽略大小写及首尾空白）反向解析消息类型。
     *
     * @param name 枚举名称，例如 {@code "LOGIN_REQ"}
     * @return 对应的消息类型；若 {@code name} 为 {@code null} 或不存在则返回 {@code null}
     */
    public static MessageType fromName(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.trim();
        for (MessageType type : values()) {
            if (type.name().equalsIgnoreCase(trimmed)) {
                return type;
            }
        }
        return null;
    }
}

package com.chat.client;

import com.chat.config.ProjectConfig;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.MessageType;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 控制台聊天客户端（ClientMain）。
 *
 * <p>通过命令行与服务器交互，覆盖注册、登录、私聊、好友列表、历史记录与登出的
 * 完整流程。它使用与浏览器客户端完全相同的服务端协议，因此也是排查协议问题的
 * 好工具。</p>
 *
 * <h2>用法</h2>
 * <pre>
 * register 10001 123456 小明     # 注册账号
 * login 10001 123456             # 登录
 * send 10002 你好                # 给 10002 发私聊
 * friends                        # 拉取好友列表
 * history 10002 20               # 拉取与 10002 的最近 20 条历史
 * logout                         # 登出（作废令牌）
 * quit                           # 退出
 * </pre>
 *
 * <h2>改造点</h2>
 * <ul>
 *     <li><b>心跳</b>：服务端为回收死连接设置了读空闲超时
 *         （{@code chat.server.socket.readTimeoutSeconds}）。客户端若长期不发数据
 *         会被判定掉线，因此本客户端启动后台心跳线程，保证挂机也不掉线；</li>
 *     <li><b>协议构造</b>：登录载荷改用 {@link JsonObject} 构造，
 *         不再手工拼接 JSON 字符串（口令含引号/反斜杠时会导致服务端解析失败）；</li>
 *     <li><b>端口来源</b>：从 {@link ProjectConfig} 读取，避免与配置文件不一致。</li>
 * </ul>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public class ClientMain {

    /** 服务器地址。 */
    private static final String HOST = ProjectConfig.get("chat.client.host", "127.0.0.1");

    /** 服务器端口（与 chat.server.socket.port 保持一致）。 */
    private static final int PORT = ProjectConfig.socketPort();

    private static ChatClient client;

    private static volatile String currentUser;

    /** 是否已登录（决定是否继续发送心跳）。 */
    private static final AtomicBoolean loggedIn = new AtomicBoolean(false);

    /**
     * 客户端入口。
     *
     * @param args 命令行参数（当前未使用）
     * @throws Exception 连接失败或 IO 异常
     */
    public static void main(String[] args) throws Exception {
        client = new ChatClient(HOST, PORT);
        System.out.println("已连接服务器 " + HOST + ":" + PORT);

        startReceiver();
        startHeartbeat();

        Scanner scanner = new Scanner(System.in);
        printHelp();
        while (true) {
            System.out.print("> ");
            String line = scanner.hasNextLine() ? scanner.nextLine().trim() : "";
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\s+");
            String cmd = parts[0].toLowerCase();
            try {
                if ("register".equals(cmd) && parts.length == 4) {
                    register(parts[1], parts[2], parts[3]);
                } else if ("login".equals(cmd) && parts.length == 3) {
                    login(parts[1], parts[2]);
                } else if ("send".equals(cmd) && parts.length >= 3) {
                    send(parts[1], line.substring(line.indexOf(parts[2])));
                } else if ("friends".equals(cmd)) {
                    friends();
                } else if ("history".equals(cmd) && parts.length >= 2) {
                    history(parts[1], parts.length >= 3 ? parseLimit(parts[2]) : 20);
                } else if ("logout".equals(cmd)) {
                    logout();
                } else if ("quit".equals(cmd) || "exit".equals(cmd)) {
                    client.close();
                    System.out.println("已退出");
                    break;
                } else {
                    printHelp();
                }
            } catch (IOException e) {
                System.err.println("发送失败: " + e.getMessage());
            }
        }
        scanner.close();
    }

    /**
     * 解析历史条数参数。
     *
     * @param raw 原始参数
     * @return 合法条数（1..100）
     */
    private static int parseLimit(String raw) {
        try {
            return Math.max(1, Math.min(Integer.parseInt(raw), 100));
        } catch (NumberFormatException e) {
            return 20;
        }
    }

    /**
     * 启动后台接收线程，持续打印服务器推送。
     */
    private static void startReceiver() {
        Thread receiver = new Thread(() -> {
            while (true) {
                ChatMessage message = client.receive(500);
                if (message != null) {
                    handleIncoming(message);
                }
            }
        }, "console-receiver");
        receiver.setDaemon(true);
        receiver.start();
    }

    /**
     * 启动心跳线程。
     *
     * <p>服务端设置了读空闲超时，客户端必须在超时窗口内持续发数据，
     * 否则会被判定为死连接并主动断开（表现为「挂机一会儿就掉线」）。</p>
     */
    private static void startHeartbeat() {
        long interval = Math.max(5, ProjectConfig.heartbeatIntervalSeconds()) * 1000L;
        Thread heartbeat = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(interval);
                    if (client != null && loggedIn.get()) {
                        try {
                            client.send(ChatMessage.builder()
                                    .type(MessageType.HEARTBEAT)
                                    .content("{}")
                                    .build());
                        } catch (IOException e) {
                            // 连接已断开：接收线程会负责提示，这里无需重复处理
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "console-heartbeat");
        heartbeat.setDaemon(true);
        heartbeat.start();
    }

    /**
     * 发送注册请求。
     *
     * @param qqId     QQ 号
     * @param password 口令
     * @param nickname 昵称
     * @throws IOException 写出失败
     */
    private static void register(String qqId, String password, String nickname) throws IOException {
        JsonObject payload = new JsonObject();
        payload.addProperty("qqId", qqId);
        payload.addProperty("password", password);
        payload.addProperty("nickname", nickname);
        client.send(ChatMessage.builder()
                .type(MessageType.REGISTER_REQ)
                .senderId(qqId)
                .content(payload.toString())
                .build());
    }

    /**
     * 发送登录请求。
     *
     * @param qqId     QQ 号
     * @param password 口令
     * @throws IOException 写出失败
     */
    private static void login(String qqId, String password) throws IOException {
        currentUser = qqId;
        JsonObject payload = new JsonObject();
        payload.addProperty("username", qqId);
        payload.addProperty("password", password);
        client.send(ChatMessage.builder()
                .type(MessageType.LOGIN_REQ)
                .senderId(qqId)
                .content(payload.toString())
                .build());
    }

    /**
     * 发送私聊消息。
     *
     * @param receiverId 接收者 QQ 号
     * @param content    正文
     * @throws IOException 写出失败
     */
    private static void send(String receiverId, String content) throws IOException {
        if (currentUser == null) {
            System.out.println("请先登录");
            return;
        }
        client.send(ChatMessage.builder()
                .type(MessageType.PRIVATE_CHAT)
                .senderId(currentUser)
                .receiverId(receiverId)
                .content(content)
                .clientMsgId(currentUser + "-" + System.nanoTime())
                .build());
        System.out.println("已发送给 " + receiverId);
    }

    /**
     * 拉取好友列表。
     *
     * @throws IOException 写出失败
     */
    private static void friends() throws IOException {
        if (currentUser == null) {
            System.out.println("请先登录");
            return;
        }
        client.send(ChatMessage.builder()
                .type(MessageType.FRIEND_LIST_REQ)
                .senderId(currentUser)
                .content("{}")
                .build());
    }

    /**
     * 拉取与指定对端的历史消息。
     *
     * @param peerId 对端 QQ 号
     * @param limit  条数
     * @throws IOException 写出失败
     */
    private static void history(String peerId, int limit) throws IOException {
        if (currentUser == null) {
            System.out.println("请先登录");
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("peerId", peerId);
        payload.addProperty("limit", limit);
        client.send(ChatMessage.builder()
                .type(MessageType.CHAT_HISTORY_REQ)
                .senderId(currentUser)
                .content(payload.toString())
                .build());
    }

    /**
     * 主动登出（服务端会作废该账号的全部令牌）。
     *
     * @throws IOException 写出失败
     */
    private static void logout() throws IOException {
        if (currentUser == null) {
            System.out.println("尚未登录");
            return;
        }
        client.send(ChatMessage.builder()
                .type(MessageType.LOGOUT_REQ)
                .senderId(currentUser)
                .content("{}")
                .build());
    }

    /**
     * 处理服务器推送的消息。
     *
     * @param message 收到的消息
     */
    private static void handleIncoming(ChatMessage message) {
        MessageType type = message.getType();
        JsonObject json = com.chat.protocol.Json.parseObject(message.getContentAsString());

        if (type == MessageType.REGISTER_RESP || type == MessageType.LOGIN_RESP) {
            boolean success = json != null && json.has("success") && json.get("success").getAsBoolean();
            String label = type == MessageType.REGISTER_RESP ? "注册" : "登录";
            if (success) {
                loggedIn.set(true);
                String nickname = json.has("nickname") && !json.get("nickname").isJsonNull()
                        ? "，昵称: " + json.get("nickname").getAsString() : "";
                System.out.println("[系统] " + label + "成功" + nickname);
            } else {
                String reason = json != null && json.has("message")
                        ? json.get("message").getAsString() : "未知原因";
                System.out.println("[系统] " + label + "失败: " + reason);
            }
            return;
        }

        if (type == MessageType.LOGOUT_RESP) {
            loggedIn.set(false);
            currentUser = null;
            System.out.println("[系统] 已登出，本地令牌与在线状态均已清除");
            return;
        }

        if (type == MessageType.MSG_ACK) {
            long msgId = json != null && json.has("msgId") ? json.get("msgId").getAsLong() : -1L;
            System.out.println("[系统] 消息已落库 (msgId=" + msgId + ")");
            return;
        }

        if (type == MessageType.PRIVATE_CHAT) {
            System.out.println("[" + message.getSenderId() + "] " + message.getContentAsString());
            return;
        }

        if (type == MessageType.FRIEND_LIST_RESP && json != null) {
            JsonArray friends = json.has("friends") ? json.getAsJsonArray("friends") : new JsonArray();
            System.out.println("[系统] 好友列表（" + friends.size() + " 人）:");
            for (int i = 0; i < friends.size(); i++) {
                JsonObject friend = friends.get(i).getAsJsonObject();
                System.out.println("  - " + friend.get("qqId").getAsString()
                        + "  " + (friend.has("nickname") ? friend.get("nickname").getAsString() : "")
                        + (friend.has("online") && friend.get("online").getAsBoolean() ? "  [在线]" : "  [离线]"));
            }
            return;
        }

        if (type == MessageType.CHAT_HISTORY_RESP && json != null) {
            JsonArray messages = json.has("messages") ? json.getAsJsonArray("messages") : new JsonArray();
            System.out.println("[系统] 历史消息（" + messages.size() + " 条，按时间升序）:");
            for (int i = 0; i < messages.size(); i++) {
                JsonObject item = messages.get(i).getAsJsonObject();
                System.out.println("  " + item.get("fromId").getAsString()
                        + " → " + item.get("toId").getAsString()
                        + " : " + item.get("content").getAsString());
            }
            return;
        }

        if (type == MessageType.ERROR) {
            String code = json != null && json.has("code") ? json.get("code").getAsString() : "ERROR";
            String text = json != null && json.has("message") ? json.get("message").getAsString() : "";
            System.out.println("[系统] 错误 " + code + ": " + text);
            return;
        }

        System.out.println("[系统] 收到 " + type + " 消息: " + message.getContentAsString());
    }

    /**
     * 打印命令帮助。
     */
    private static void printHelp() {
        System.out.println("命令: register <qq号> <密码> <昵称> | login <qq号> <密码> | "
                + "send <接收者qq号> <内容> | friends | history <对端qq号> [条数] | logout | quit");
    }
}

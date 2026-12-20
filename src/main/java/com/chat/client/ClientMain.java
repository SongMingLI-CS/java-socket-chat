package com.chat.client;

import com.chat.config.ProjectConfig;
import com.chat.protocol.*;
import com.google.gson.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Interactive client for a trusted local server. Pending sends are never silently replayed. */
public final class ClientMain {
    private String me;
    private String authenticating;
    private final Set<String> pending = new LinkedHashSet<>();
    private static final String HELP = (System.console() == null
            ? "register 账号 密码 昵称 | login 账号 密码"
            : "register 账号 昵称 | login 账号（回车后输入密码）")
            + " | send 账号 正文 | "
            + "group 群号 正文 | friends | history 账号 [条数] | ghistory 群号 | status 发送编号 | logout | quit\n"
            + "groups | members 群号 | invite 群号 好友 版本 | remove 群号 成员 版本 | leave 群号 版本 | change 操作号";

    public static void main(String[] args) throws Exception {
        try (ChatClient client = new ChatClient(ProjectConfig.get("chat.client.host", "127.0.0.1"),
                ProjectConfig.socketPort())) {
            new ClientMain().run(client);
        }
    }

    private static final class Input {
        final String line;
        final char[] password;
        Input(String line, char[] password) {
            this.line = line.strip();
            this.password = password;
        }
        void clear() { if (password != null) Arrays.fill(password, '\0'); }
    }

    // Read credentials on the input thread so the main loop can still receive and send heartbeats.
    private static void readCommands(BlockingQueue<Input> lines) {
        try {
            Console console = System.console();
            if (console == null) {
                try (Scanner scanner = new Scanner(System.in)) {
                    while (scanner.hasNextLine()) lines.put(new Input(scanner.nextLine(), null));
                }
            } else {
                for (String line; (line = console.readLine()) != null;) {
                    String[] fields = line.strip().split("\\s+", 3);
                    boolean login = fields[0].equalsIgnoreCase("login");
                    boolean register = fields[0].equalsIgnoreCase("register");
                    if (login && fields.length != 2 || register && fields.length != 3) {
                        System.out.println(HELP);
                        continue;
                    }
                    char[] secret = login || register ? console.readPassword("密码：") : null;
                    if ((login || register) && secret == null) break;
                    lines.put(new Input(line, secret));
                }
            }
            lines.put(new Input("quit", null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run(ChatClient client) throws Exception {
        BlockingQueue<Input> lines = new ArrayBlockingQueue<>(32);
        Thread input = new Thread(() -> readCommands(lines), "chat-console");
        input.setDaemon(true);
        input.start();
        System.out.println(HELP);
        long heartbeat = 0;
        try {
            while (client.isRunning() || client.hasMessages()) {
                ChatMessage frame = client.receive(70);
                if (frame != null) handle(frame);
                if (!client.isRunning()) continue;
                if (me != null && System.nanoTime() >= heartbeat) {
                    client.send(ChatMessage.builder().type(MessageType.HEARTBEAT).content("{}").build());
                    heartbeat = System.nanoTime() + TimeUnit.SECONDS.toNanos(ProjectConfig.heartbeatIntervalSeconds());
                }
                Input item = lines.poll();
                if (item == null || item.line.isBlank()) continue;
                if ("quit".equalsIgnoreCase(item.line)) break;
                try { command(client, item); }
                catch (IllegalArgumentException e) { System.out.println(HELP); }
                finally { item.clear(); }
            }
        } finally {
            input.interrupt();
            lines.forEach(Input::clear);
            if (client.endReason() != null) System.out.println(client.endReason());
            if (!pending.isEmpty()) System.out.println("仍有 " + pending.size() + " 条待核实，请重连查历史");
        }
    }

    private void command(ChatClient client, Input item) throws IOException {
        String[] p = item.line.split("\\s+", 3);
        String cmd = p[0].toLowerCase(Locale.ROOT);
        String tag = UUID.randomUUID().toString();
        ChatMessage.Builder b = ChatMessage.builder().clientMsgId(tag).senderId(me);
        JsonObject payload = new JsonObject();
        if (cmd.equals("login") || cmd.equals("register")) {
            if (me != null || authenticating != null) { System.out.println("请先结束当前登录"); return; }
            if (p.length < 3 && item.password == null) throw new IllegalArgumentException();
            if (cmd.equals("register")) {
                String[] part = item.password != null ? new String[]{new String(item.password), p[2]}
                        : p[2].split("\\s+", 2);
                if (part.length != 2) throw new IllegalArgumentException();
                b.type(MessageType.REGISTER_REQ);
                payload.addProperty("qqId", p[1]);
                payload.addProperty("password", part[0]);
                payload.addProperty("nickname", part[1]);
            } else {
                b.type(MessageType.LOGIN_REQ);
                authenticating = tag;
                payload.addProperty("username", p[1]);
                payload.addProperty("password", item.password == null ? p[2] : new String(item.password));
                payload.addProperty("rememberRequested", false);
            }
        } else if (me == null) {
            System.out.println("请先登录");
            return;
        } else if (cmd.equals("friends")) b.type(MessageType.FRIEND_LIST_REQ);
        else if (cmd.equals("groups")) b.type(MessageType.GROUP_LIST_REQ);
        else if (cmd.equals("members") && p.length == 2) {
            b.type(MessageType.GROUP_MEMBERS_REQ);
            payload.addProperty("groupId", p[1]);
        } else if (cmd.equals("change") && p.length == 2) {
            b.type(MessageType.GROUP_CHANGE_REQ);
            payload.addProperty("action", "status");
            payload.addProperty("requestKey", p[1]);
        } else if ((cmd.equals("invite") || cmd.equals("remove") || cmd.equals("leave")) && p.length == 3) {
            String[] args = cmd.equals("leave") ? new String[]{me,p[2]} : p[2].split("\\s+");
            if (args.length != 2) throw new IllegalArgumentException();
            b.type(MessageType.GROUP_CHANGE_REQ);
            payload.addProperty("action", cmd);
            payload.addProperty("groupId", p[1]);
            payload.addProperty("qqId", args[0]);
            payload.addProperty("revision", args[1]);
            System.out.println("成员操作号 " + tag);
        } else if (cmd.equals("logout")) b.type(MessageType.LOGOUT_REQ);
        else if ((cmd.equals("send") || cmd.equals("group")) && p.length == 3) {
            if (pending.size() >= 128) { System.out.println("请先核实未确认消息"); return; }
            pending.add(tag);
            client.send(b.type(cmd.equals("send") ? MessageType.PRIVATE_CHAT : MessageType.GROUP_CHAT)
                    .receiverId(p[1]).content(p[2]).build());
            System.out.println("等待服务器确认 " + tag);
            return;
        } else if (cmd.equals("status") && p.length == 2) {
            b.type(MessageType.MSG_STATUS_REQ);
            payload.addProperty("clientMsgId", p[1]);
        } else if ((cmd.equals("history") || cmd.equals("ghistory")) && p.length >= 2) {
            b.type(MessageType.CHAT_HISTORY_REQ);
            payload.addProperty("peerId", p[1]);
            payload.addProperty("group", cmd.equals("ghistory"));
            payload.addProperty("limit", p.length == 3 ? Integer.parseInt(p[2]) : 30);
        } else throw new IllegalArgumentException();
        client.send(b.content(payload.toString()).build());
    }

    private void handle(ChatMessage frame) {
        MessageType type = frame.getType();
        String tag = frame.getClientMsgId();
        if (type == MessageType.PRIVATE_CHAT || type == MessageType.GROUP_CHAT) {
            System.out.println("[" + frame.getSenderId() + "] " + frame.getContentAsString());
            return;
        }
        JsonObject result = Json.parseObject(frame.getContentAsString());
        if (result == null) return;
        if (type == MessageType.LOGIN_RESP && Objects.equals(authenticating, tag)) {
            authenticating = null;
            me = Json.readBoolean(result, "success", false) ? Json.readString(result, "qqId", null) : null;
            System.out.println(me == null ? Json.readString(result, "message", "登录失败") : "登录成功 " + me);
        } else if (type == MessageType.REGISTER_RESP) {
            System.out.println(Json.readBoolean(result, "success", false) ? "注册成功，请登录" :
                    Json.readString(result, "message", "注册失败"));
        } else if (type == MessageType.MSG_ACK && pending.remove(Json.readString(result, "clientMsgId", null))) {
            System.out.println("已保存 #" + result.get("msgId"));
        } else if (type == MessageType.MSG_STATUS_RESP && !Json.readBoolean(result, "success", false)) {
            System.out.println("未能核实，" + Json.readString(result, "message", "请稍后重试"));
        } else if (type == MessageType.MSG_STATUS_RESP) {
            if (Json.readBoolean(result, "found", false)) {
                pending.remove(Json.readString(result, "clientMsgId", null));
                System.out.println("已保存 #" + result.getAsJsonObject("message").get("msgId"));
            } else System.out.println("暂未查到保存记录");
        } else if (type == MessageType.LOGOUT_RESP) {
            me = null;
            System.out.println("complete".equals(Json.readString(result, "revocation", "")) ?
                    "已退出，登录凭据已撤销" : "已退出，撤销结果待确认");
        } else if (type == MessageType.ERROR) {
            if (Objects.equals(tag, authenticating)) authenticating = null;
            String code = Json.readString(result, "code", "");
            if (!code.equals("INTERNAL_ERROR") && !code.equals("SERVICE_UNAVAILABLE")) pending.remove(tag);
            System.out.println(Json.readString(result, "message", "请求失败"));
        } else if (!Json.readBoolean(result, "success", true)) {
            System.out.println(Json.readString(result, "message", "请求失败，请稍后重试"));
        } else if (type == MessageType.GROUP_LIST_RESP) {
            for (JsonElement item : result.getAsJsonArray("groups")) {
                JsonObject group = item.getAsJsonObject();
                System.out.println("群 " + group.get("groupId") + " " + group.get("name").getAsString());
            }
        } else if (type == MessageType.GROUP_MEMBERS_RESP) {
            System.out.println("名单版本 " + result.get("revision").getAsString());
            for (JsonElement item : result.getAsJsonArray("members"))
                System.out.println("成员 " + item.getAsJsonObject().get("qqId").getAsString());
        } else if (type == MessageType.GROUP_CHANGE_RESP) {
            System.out.println(result.has("revision") ? "操作已保存，版本 " + result.get("revision").getAsString()
                    : "暂未查到该操作，请核对最新名单");
        } else if (type == MessageType.GROUP_CHANGED) {
            System.out.println("群成员已变更，请用 groups 和 members 重新核对");
        } else if (type == MessageType.CHAT_HISTORY_RESP && result.has("messages")) {
            for (JsonElement item : result.getAsJsonArray("messages")) {
                JsonObject m = item.getAsJsonObject();
                System.out.println(m.get("fromId").getAsString() + "  " + m.get("content").getAsString());
            }
        } else if (type == MessageType.FRIEND_LIST_RESP && result.has("friends")) {
            for (JsonElement item : result.getAsJsonArray("friends")) {
                JsonObject f = item.getAsJsonObject();
                System.out.println(f.get("qqId").getAsString() + "  " + f.get("nickname").getAsString());
            }
        }
    }
}

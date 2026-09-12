# Java 多线程聊天室（Socket + WebSocket + MySQL）

一个用 Java SE 核心技术实现的即时通讯系统：**原生 Socket（Java 对象序列化）** 与
**浏览器 WebSocket（JSON）** 双接入层共用同一套业务处理器、同一套 MySQL 持久化。

消息真正落库、历史可翻页、未读可回执、令牌可作废——刷新页面不会丢数据。

---

## 🌟 功能

| 模块 | 能力 | 持久化 |
| --- | --- | --- |
| 账号 | 注册 / 口令登录 / **令牌免密登录（滑动续期）** / 登出（作废令牌） | `users`、`user_tokens` |
| 好友 | **申请 → 同意/拒绝**流程、好友列表（含实时在线态）、删除好友 | `friend_requests`、`friends` |
| 聊天 | 私聊、群聊、**消息落库**、游标分页历史、已读回执、未读角标、发送回执（幂等去重） | `messages` |
| 会话 | 会话列表（最后一条消息 + 未读数）、置顶、删除会话（隐藏） | `messages` 聚合 + `conv_state` |
| 群组 | 创建群、群列表、群成员校验后广播 | `chat_groups`、`group_members` |
| 用户 | 服务端模糊检索（昵称 / QQ）、编辑资料（昵称 / 签名 / 头像） | `users` |
| 运维 | 自动建库 + 版本化迁移、连接池、限流、读空闲回收、过期令牌清理、冷数据归档、结构化日志 | `schema_version`、`messages_archive` |

前端为**零依赖原生 JS**（`web/js/app.js`），包含登录、会话列表、气泡聊天、
好友申请、搜索、资料编辑、群聊、断线自动重连与心跳。

---

## 🛠️ 技术栈

* **核心**：Java SE（JDK 11+，`maven.compiler.release=11`）
* **网络**：`java.net.ServerSocket` / `Socket`（对象序列化协议）、
  [Java-WebSocket](https://github.com/TooTallNate/Java-WebSocket)（浏览器 JSON 协议）
* **数据库**：MySQL 8.0 + JDBC（`PreparedStatement` 全覆盖，无字符串拼接 SQL）
* **JSON**：Gson
* **日志**：`java.util.logging` + SLF4J → JUL 桥接（第三方库日志统一汇入）
* **HTTP**：JDK 内置 `com.sun.net.httpserver`（内置静态资源服务，含 classpath 回退）
* **测试**：JUnit 5（单元 + 真实 MySQL 集成 + 端到端 WebSocket 流程）
* **设计要点**：反射 + 注解路由、动态代理（连接池）、
  `ThreadLocal` 连接上下文、`ConcurrentHashMap` 会话表

---

## 🚀 运行

### 1. 准备

1. 安装 JDK 11+ 与 MySQL 8.0（保持运行）。
2. 复制配置样例并填写数据库口令：

```bash
cp config/chat.properties.example config/chat.properties
# 编辑 config/chat.properties，至少填写 chat.db.password
```

> `config/chat.properties` 已被 `.gitignore` 忽略，**不会**进入版本库。
> 也可改用环境变量（`CHAT_DB_PASSWORD` 等）或 `-Dchat.db.password=...`。
> 优先级：`-D` 系统属性 > 环境变量 > 配置文件 > 内置默认值。

### 2. 构建

```bash
mvn clean package
```

产出：

- `target/java-socket-chat.jar` —— 普通 jar（需自行提供依赖）
- `target/java-socket-chat-jar-with-dependencies.jar` —— **可直接运行的胖包**

### 3. 启动

```bash
java -jar target/java-socket-chat-jar-with-dependencies.jar
```

启动时会自动完成：数据库连通性自检 → 自动建库 → 执行版本化迁移 →
把残留在线状态复位 → 扫描注册处理器 → 启动三个服务。

```
2026-09-10 20:35:45.372 INFO [c.c.s.ServerMain] 数据库连接正常
2026-09-10 20:35:45.431 INFO [c.c.d.SchemaMigrator] 数据库结构已是最新，无需迁移（共 7 个脚本）
2026-09-10 20:35:45.470 INFO [c.c.s.r.MessageRouter] 包 [com.chat.server.handler] 扫描完成，共注册 19 个消息处理器
2026-09-10 20:35:45.541 INFO [c.c.w.ChatWebSocketServer] WebSocket 服务器已启动，监听端口 18089
2026-09-10 20:35:45.542 INFO [c.c.s.ServerMain] 前端页面已就绪: http://localhost:8090
2026-09-10 20:35:45.551 INFO [c.c.s.ServerMain] Socket 服务器已启动，监听端口 18088
```

### 4. 使用

* **浏览器客户端**：打开 <http://localhost:8090>，注册两个账号即可互聊。
  > 若前端由其它端口托管，可用 `?ws=18089` 指定 WebSocket 端口。
* **控制台客户端**：

```bash
java -cp target/java-socket-chat-jar-with-dependencies.jar com.chat.client.ClientMain

register 10001 123456 小明
login 10001 123456
send 10002 你好
friends
history 10002 20
logout
quit
```

---

## ⚙️ 配置项

全部配置见 `config/chat.properties.example`，常用项：

| 配置键 | 默认值 | 说明 |
| --- | --- | --- |
| `chat.db.url` / `chat.db.user` / `chat.db.password` | localhost / root / 必填 | 数据库连接（库不存在会自动创建） |
| `chat.db.pool.maxSize` | 10 | 连接池上限 |
| `chat.server.socket.port` | 18088 | 原生 Socket 端口 |
| `chat.server.ws.port` | 18089 | 浏览器 WebSocket 端口 |
| `chat.server.http.port` | 8090 | 内置静态资源端口 |
| `chat.server.http.enabled` | true | 生产可关闭，改由 Nginx 托管 `web/` |
| `chat.server.socket.readTimeoutSeconds` | 120 | 读空闲超时，用于回收死连接 |
| `chat.server.heartbeatIntervalSeconds` | 25 | 下发给前端的心跳间隔 |
| `chat.server.rateLimit.*` | 60 条 / 10 秒 | 单连接限流（防暴破与刷表） |
| `chat.security.tokenTtlHours` | 168 | 登录令牌有效期（滑动续期） |
| `chat.security.allowedOrigins` | localhost:8090 | WebSocket Origin 白名单（留空则不校验） |
| `chat.maintenance.archiveEnabled` | true | 是否启用聊天记录冷归档 |

---

## 🗄️ 数据库

结构由 `src/main/resources/db/migration/V*.sql` **版本化管理**，启动时自动执行，
版本记录写入 `schema_version` 表（含 SHA-256 校验和，可检测「脚本被改但版本号没动」）。

| 表 | 用途 |
| --- | --- |
| `users` | 账号、昵称、口令哈希、签名、头像、在线状态 |
| `user_tokens` | 登录令牌（滑动续期、登出即作废） |
| `friends` | 双向好友关系 |
| `friend_requests` | 好友申请状态机（待处理 / 已同意 / 已拒绝） |
| `messages` | 聊天记录主表（幂等唯一键 + 多种查询索引） |
| `messages_archive` | 冷数据归档表（按 `msg_id` 分区） |
| `conv_state` | 会话置顶 / 隐藏 |
| `chat_groups` / `group_members` | 群与群成员 |
| `offline_messages` | 早期版本的离线消息表（保留以兼容旧库；当前实现以 `messages.is_read` 为准） |
| `schema_version` | 迁移版本记录 |

`src/main/resources/db/schema.sql` 是**由迁移脚本自动拼装**的全量 DDL，
供人工建库或审阅；修改结构请新增迁移脚本，不要直接改它。

---

## 🧪 测试

```bash
mvn test
```

* **单元测试**：口令哈希、输入校验、协议编解码、SQL 切分、配置、限流、会话管理
* **集成测试**：连真实 MySQL，逐表验证 CRUD、幂等写入、游标分页、已读回执、
  好友申请越权拦截、归档搬迁（使用独立库 `chat_system_test`，**不会**触碰业务库）
* **端到端测试**：在测试进程内启动真实 WebSocket 服务端，驱动「注册 → 登录 →
  好友申请 → 同意 → 发消息 → 落库 → 拉历史 → 已读 → 会话列表 → 登出作废令牌」全流程

---

## 📁 目录结构

```
config/                      本地配置（chat.properties 不入库，example 入库）
src/main/java/com/chat/
  client/                    控制台客户端（ChatClient 网络内核 + ClientMain 命令循环）
  config/                    配置中心（系统属性 / 环境变量 / 配置文件 / 默认值）
  dao/                       数据访问层（User / Friend / FriendRequest / Message /
                             ConversationState / ChatGroup / UserToken）
  db/                        连接池、版本化迁移器
  entity/                    实体（与数据库表一一对应）
  protocol/                  协议（ChatMessage / MessageType / Json）
  server/                    服务端（启动、连接处理、会话、路由、限流、维护任务）
    handler/                 业务处理器（@MessageHandler 注解自动注册）
  util/                      工具（DBUtil / PasswordUtil / Validator / 类路径扫描 等）
  websocket/                 WebSocket 网关、JSON 编解码、静态资源服务
src/main/resources/db/
  migration/V*.sql           版本化迁移脚本（结构的唯一事实来源）
  schema.sql                 由迁移脚本拼装的全量 DDL
src/test/java/com/chat/      单元 / 集成 / 端到端测试
web/                         浏览器前端（index.html + css/ + js/）
```

---

## 🔒 安全说明

* 口令以哈希形式落库，源码中**不含任何明文口令**；日志打印配置时自动脱敏。
* 令牌替代口令持久化在客户端，登出即作废，并支持滑动续期。
* 除注册 / 登录 / 心跳外，所有消息在路由层统一校验登录态（防止漏判）。
* 好友关系必须经「申请 → 同意」，无法单方面把自己塞进他人好友列表。
* 群消息发送前校验群成员身份。
* 所有 SQL 使用 `PreparedStatement`；静态资源服务做目录穿越防护。
* 单连接限流，缓解口令暴力破解与注册刷表。

> 生产部署建议：启用 HTTPS/WSS、明确设置 `chat.security.allowedOrigins`、
> 关闭内置静态服务改用 Nginx、并把数据库口令交由密钥管理系统注入。
>
> 已知取舍：口令使用无盐 SHA-256（零额外依赖）。若安全等级要求更高，
> 建议引入 BCrypt / Argon2 等慢哈希算法替换 `PasswordUtil`。

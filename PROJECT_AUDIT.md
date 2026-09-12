# 项目审计与改造报告（PROJECT_AUDIT）

> 审计时间：2026-09-10 · 代码版本：1.3.0
> 结论口径：以「数据是否真正落到 MySQL / 浏览器端是否真的能用」为准，而非「页面能不能打开」。

---

## 1. 架构地图

**改造后**

```
浏览器 (web/index.html + web/js/app.js)
   │  ① ws://host:18089   JSON 文本帧
   ▼
ChatWebSocketServer ──► JsonCodec ──►┐
                                     │
原生客户端 (Java 对象序列化)          ├─► MessageRouter（反射 + @MessageHandler 注解）
   │  ② :18088                        │        │ 限流 / 登录门禁 / 异常兜底
   ▼                                  │        ▼
ClientHandler ───────────────────────┘   19 个 Handler
                                              │
                                              ▼
      DAO 层（User / Friend / FriendRequest / Message /
              ConversationState / ChatGroup / UserToken）
                                              │
                                              ▼
              ConnectionPool（动态代理池化）──► MySQL 8.0
                                                  ├ users / user_tokens
                                                  ├ friends / friend_requests
                                                  ├ messages / messages_archive
                                                  ├ conv_state
                                                  └ chat_groups / group_members
静态资源服务 :8090（文件系统 → classpath 回退）
后台维护：过期令牌清理 + 聊天记录冷归档
结构管理：SchemaMigrator + schema_version（SHA-256 校验）
```

**改造前**

```
浏览器 (index.html + style.css)  ← web/js/app.js 根本不存在 → 前端 0 功能
   ✗ 断裂（没有任何 WebSocket 代码）

原生 Socket :18088 → ClientHandler → MessageRouter → 6 个 Handler
                                          │
                                          ▼
                    DAO（每次 DriverManager.getConnection 新建连接）
                                          │
                                          ▼
                    MySQL：只用 users / friends / offline_messages 三张表
                          在线私聊消息完全不落库
```

**技术栈**：Java SE 11+、MySQL 8.0 + JDBC、Gson、Java-WebSocket、
JDK 内置 HttpServer、JUnit 5、`java.util.logging`（+ SLF4J 桥接）。

---

## 2. 功能矩阵（真实性分级）

分级含义：L0 纯 UI；L1 UI + mock；L2 有 API 但数据是假的；L3 真实数据库；
L4 完整持久化 + 错误处理；L5 生产可用。

| 功能 | 改造前 | 改造后 | 现在等级 |
| --- | --- | --- | --- |
| 注册 | 后端真实，但**前端无代码**（浏览器不可用） | 前端 + 后端 + `users` 落库 + 校验 | **L5** |
| 登录 | 同上 | 前端 + 口令校验 + 令牌签发 + 状态写库 | **L5** |
| 令牌免密登录 | ❌ 不存在 | `user_tokens` + 滑动续期 | **L5** |
| 登出 | ❌ 不存在（关页面即"登出"） | 回执 + 状态归零 + **令牌全量作废** + 关连接 | **L5** |
| 私聊 | 在线只做内存转发，**不落库**；刷新即丢；发送者可被伪造 | 先落库 → 回执 → 转发；身份取自服务端会话 | **L5** |
| 历史消息 | ❌ 不存在 | 游标分页（`beforeMsgId`），升序返回，limit 收敛 | **L5** |
| 已读回执 / 未读角标 | ❌ 不存在 | `MSG_READ_REQ` + `messages.is_read` + 会话列表未读数 | **L5** |
| 离线消息 | 写 `offline_messages`，登录时推送并标记已读 | 以 `messages.is_read` 为唯一事实来源，登录后按会话拉取 | **L5** |
| 会话列表 | ❌ 不存在 | `messages` SQL 聚合（最后一条 + 未读）+ `conv_state` 置顶/隐藏 | **L5** |
| 好友列表 | 后端真实，前端无代码 | 含在线态、未读数、待处理申请数 | **L5** |
| 加好友 | **单向立即生效**（越权写入：任何人可把自己塞进他人列表） | 改为「申请 → 同意」状态机，仅接收方可处理 | **L5** |
| 删除好友 | 后端真实 | 保留，双向删除 | **L4** |
| 用户搜索 | ❌ 只有一个本地 `filter` 的输入框 | 服务端 `LIKE` 检索（昵称 / QQ），带上限与好友标记 | **L5** |
| 编辑资料 | ❌ 不存在（`avatar_url`/`signature` 列从未被写） | 昵称 / 签名 / 头像，长度校验，仅能改自己 | **L5** |
| 群聊 | 枚举里有 `GROUP_CHAT` 但**无表、无处理器** | 建群 / 群列表 / 成员校验后落库并扇出 | **L4** |
| 心跳 | 类型已定义但**无处理器**，被路由丢弃并刷警告 | `HeartbeatHandler` 回 `HEARTBEAT_RESP`；服务端读超时回收死连接 | **L5** |
| 在线状态 | 只在内存，`users.status` 永不更新 | 登录/登出写库 + 启动复位 + 好友广播 | **L5** |
| 冷数据归档 | `messages_archive` 表存在但无人维护 | 定时任务 + 同事务搬迁 | **L4** |
| 浏览器前端 | **`web/js/app.js` 文件不存在**，页面无任何交互 | 完整实现（重连 / 心跳 / 乐观渲染 / 三态） | **L5** |
| 样式 | 缺 `chat-head`/`messages`/`.msg`/`.modal`/`.toast` 等，右半屏与弹窗无样式 | 已补齐 | **L5** |

---

## 3. Mock / 假数据审计

**结论：生产代码路径中不存在 mock / fake / placeholder 数据。**

| 检查项 | 结果 |
| --- | --- |
| `Math.random()` 生成业务数据 | 无。唯一随机用途是 `SecureRandom` 生成登录令牌（密码学用途） |
| `setTimeout` 伪造异步结果 | 无。前端 `setTimeout` 仅用于重连退避、Toast 消失、弹窗延时关闭 |
| `Promise.resolve` 假异步 | 无（前端为原生回调风格，未伪造 Promise） |
| 硬编码数组/对象作为数据源 | 无。会话/好友/申请/群/搜索/历史全部来自服务端响应 |
| `localStorage` 作为业务存储 | **仅**存 `chat.token`（勾选"记住我"时）与 `chat.lastUser`（回填输入框）。业务数据一律走服务端 |
| 失败后 fallback 到假数据 | 无。失败一律返回带错误码的错误帧，前端展示可读提示 |
| `TODO` / `FIXME` / `HACK` / `not implemented` | 无 |
| hardcoded 端口 / 口令 | 端口全部来自配置；**源码中已无任何明文口令** |

前端唯一"本地构造"的数据是**乐观气泡**：发送时先用 `clientMsgId` 占位渲染，
收到 `MSG_ACK` 后替换为服务端 `msgId`，失败则标红并可重试。这是标准乐观 UI 模式，
最终一定被服务端回执校正，不属于假数据。

`offline_messages` 表：当前实现不再使用（以 `messages.is_read` 为准）。
该表**保留**在迁移脚本中以兼容已存在的老库与其它使用方，属于**有意保留的兼容结构**，
而非遗漏的死代码；相应的 Java DAO/实体已删除，避免留下无人引用的死类。

---

## 4. 消息/接口真实性矩阵

WebSocket 无 REST 端点，等价物是「消息类型 → 处理器」矩阵。
共 19 个处理器，全部有真实业务逻辑（无空实现、无直接返回成功）。

| 请求类型 | 处理器 | 参数校验 | 权限（SQL/身份侧） | 落库 | 错误码 |
| --- | --- | --- | --- | --- | --- |
| `REGISTER_REQ` | RegisterHandler | 账号/口令/昵称 + 唯一性 | — | `users` INSERT | ✅ |
| `LOGIN_REQ` | LoginHandler | 账号/口令或令牌 | 哈希比对 / 令牌有效期 | `user_tokens` UPSERT、`users.status` | ✅ |
| `LOGOUT_REQ` | LogoutHandler | 登录态 | 会话身份 | `user_tokens` DELETE、`users.status` | ✅ |
| `HEARTBEAT` | HeartbeatHandler | — | — | — | ✅ |
| `PRIVATE_CHAT` | PrivateChatHandler | 正文/接收者/自聊 | **身份取自服务端上下文**，接收者须存在 | `messages` INSERT | ✅ |
| `GROUP_CHAT` | GroupChatHandler | 群号/正文 | **群成员校验** + 群存在 | `messages` INSERT | ✅ |
| `CHAT_HISTORY_REQ` | ChatHistoryHandler | peerId/limit | 只能查自己的会话（SQL 带 from/to） | SELECT（游标） | ✅ |
| `MSG_READ_REQ` | MessageReadHandler | peerId/lastMsgId | SQL 固定 `to_id = 当前用户` | `messages` UPDATE | ✅ |
| `CONVERSATION_LIST_REQ` | ConversationListHandler | 登录态 | 按当前用户聚合 | SELECT + 多表 | ✅ |
| `CONV_UPDATE_REQ` | ConversationUpdateHandler | peerId/action | 按当前用户 | `conv_state` UPSERT | ✅ |
| `USER_SEARCH_REQ` | UserSearchHandler | 关键字/limit | 登录态 | `users` LIKE | ✅ |
| `PROFILE_UPDATE_REQ` | ProfileUpdateHandler | 长度校验 | **只能改自己**（无 userId 入参） | `users` UPDATE | ✅ |
| `FRIEND_ADD_REQ` | FriendAddHandler | 账号/自加/已好友/重复 | 申请人为当前用户 | `friend_requests` INSERT | ✅ |
| `FRIEND_REQ_LIST` | FriendRequestListHandler | 登录态 | 按当前用户 | SELECT（联表昵称） | ✅ |
| `FRIEND_REQ_HANDLE` | FriendRequestHandleHandler | requestId/accept | 仅接收方（DAO 再兜底） | `friend_requests` UPDATE、`friends` INSERT | ✅ |
| `FRIEND_LIST_REQ` | FriendListHandler | 登录态 | 按当前用户 | SELECT + 未读聚合 | ✅ |
| `FRIEND_REMOVE_REQ` | FriendRemoveHandler | 好友关系存在 | 按当前用户 | `friends` DELETE | ✅ |
| `GROUP_CREATE_REQ` | GroupCreateHandler | 群名/成员有效性 | 群主为当前用户 | 两表同事务 | ✅ |
| `GROUP_LIST_REQ` | GroupListHandler | 登录态 | 按当前用户 | SELECT + COUNT | ✅ |

**路由层统一保障**（改造前分散在各处理器，容易漏判）：

1. 单连接限流（超限回 `RATE_LIMITED`）；
2. 统一登录门禁：仅注册 / 登录 / 心跳允许匿名，其余一律要求已认证；
3. 处理器异常兜底：异常不再击穿连接，记录 SEVERE 并回 `INTERNAL_ERROR`。

---

## 5. 数据库审计

### 5.1 结构

11 张表，全部由版本化迁移创建（`V1`、`V5`–`V10`），版本记录在 `schema_version`。
**未做任何破坏性变更**：全部 `CREATE TABLE IF NOT EXISTS`，
不删表、不删列、不改列类型，因此对已存在的老库是安全增量。

### 5.2 逐实体 CRUD 核查（均有自动化测试覆盖）

| 实体 | Create | Read | Update | Delete |
| --- | --- | --- | --- | --- |
| `users` | `save` | `findByQqId` / `findProfilesByIds` / `search` / `countAll` | `updateStatus` / `resetAllStatusToOffline` / `updateProfile` | 由外键级联 |
| `user_tokens` | `save` | `findByToken` | `touch`（滑动续期） | `deleteByToken` / `deleteByUser` / `deleteExpired` |
| `friends` | `addFriendship`（双向） | `isFriend` / `findFriendIds` / `findFriendProfiles` | — | `removeFriendship`（双向） |
| `friend_requests` | `create` | `findById` / `findReceived` / `findSent` / `hasPending` / `countPending` | `updateStatus`（仅接收方、仅待处理） | 由外键级联 |
| `messages` | `save`（幂等） | `findHistory` / `findGroupHistory` / `findConversations` / `countUnread(Total)` / `countAll` | `markRead` | `archiveReadMessages`（搬移） |
| `messages_archive` | `archiveReadMessages` | 归档查询 | — | — |
| `conv_state` | `apply`（upsert） | `findByUser` | `apply` | `delete` |
| `chat_groups` / `group_members` | `create`（同事务） | `findById` / `findGroupsOf` / `findMemberIds` / `isMember` | — | 由外键级联 |
| `schema_version` | 迁移器 | `currentVersion` / 校验和比对 | — | — |

### 5.3 类型与迁移一致性

* 实体字段与列名逐一对应（含 `created_at` / `send_time` / `is_read` 等）；
* Java 侧长度上限与列宽对齐（昵称 50、签名 255、`client_msg_id` 64…），
  由 `Validator` 在入库前拦截，避免「插入失败」变成运行期异常；
* `messages.send_time` 无数据库默认值，DAO 显式写入，杜绝 `NULL` 造成的时序错乱。

---

## 6. 安全审计

| 项目 | 结论 |
| --- | --- |
| 源码中的密钥 | **已清除**。`DBUtil` 原先硬编码数据库口令，现改为 `ProjectConfig` 分级读取，日志打印时自动脱敏（`******(13 chars)`） |
| 版本库泄露面 | `config/chat.properties` 与 `target/` 均已加入 `.gitignore`；样例文件 `*.example` 保留 |
| 口令存储 | SHA-256 哈希，不落明文。**已知取舍**：无盐 SHA-256（零依赖），建议后续替换为 BCrypt/Argon2 |
| 认证 | 路由层统一门禁 + 令牌有效期校验；令牌 32 字节 `SecureRandom` |
| 越权（IDOR） | 消息读取 SQL 强制带当前用户；已读标记 SQL 固定 `to_id = 当前用户`；好友申请仅接收方可处理（应用层 + SQL 双层） |
| 身份伪造 | 私聊/群聊发送者一律取自服务端 `ChannelContext`，**不再信任报文中的 `senderId`** |
| 注入 | 全部 `PreparedStatement`；`UserDao.updateProfile` 的动态 SET 仅拼接**固定列名**，值仍走占位符 |
| 目录穿越 | 静态资源路径归一化后强制校验仍在根目录内（已实测 `/../config/chat.properties` 返回 404） |
| CSWSH | WebSocket Origin 白名单（空 Origin 放行，见下） |
| 暴力破解 / 刷表 | 单连接固定窗口限流 |
| 资源耗尽 | 有界线程池 + 连接池 + **读空闲超时回收** + 消息长度/分页上限 |
| 客户端 secret | 浏览器端不持有任何服务端密钥 |

**关于空 Origin 的处理（实测踩坑）**：最初的实现只判断 `origin != null`，
而 Java-WebSocket 等非浏览器客户端会发送**空字符串** Origin，
导致所有非浏览器连接一连上就被服务端关闭。现规则为：
白名单为空则不校验；Origin 缺失或为空则放行（浏览器必然携带 Origin，
非浏览器客户端天然没有）；Origin 非空且不在白名单才拒绝。

---

## 7. 完成的工作（按阶段）

**P0**
1. 补齐 `web/js/app.js`（此前完全缺失），实现真实 WebSocket 客户端。
2. 清除源码中的明文数据库口令，改为配置中心 + 脱敏日志 + gitignore。
3. 补齐前端缺失的 CSS（聊天区/气泡/弹窗/Toast），页面从"半张脸"变为完整可用。

**P1**
4. 消息真正落库（`messages`）+ 发送回执 + 幂等去重（`client_msg_id` 唯一键）。
5. 历史消息游标分页、已读回执、未读角标、会话列表聚合。
6. 令牌体系（`user_tokens` + 滑动续期 + 登出作废）、登出全链路。
7. 好友申请状态机，修复「单方面加好友」越权写入。
8. 心跳处理器 + 服务端读空闲超时（修复线程池被空闲连接占满的可用性缺陷）。
9. 连接池（动态代理实现，`try-with-resources` 语义透明）。
10. 版本化迁移器 + 自动建库 + 启动自检 + 在线状态复位。
11. jar 内扫描支持（修复「打包后一个处理器都注册不上」的致命缺陷）。
12. 用户搜索、资料编辑、群聊全链路。
13. 过期令牌清理 + 聊天记录冷归档后台任务。
14. 测试体系：63 个测试（单元 / 真实 MySQL 集成 / 端到端 WebSocket 全流程）。

**P2**
15. 统一错误码体系（`ErrorCode` + 结构化错误帧）+ 全局异常兜底。
16. 输入校验收敛到 `Validator`，长度与列宽对齐。
17. 单连接限流；登录态统一门禁。
18. 结构化单行日志 + 配置来源诊断（敏感值脱敏）。
19. 静态资源缓存头 / `nosniff` / 方法限制 / classpath 回退。
20. 优雅停机（JVM 钩子释放连接池、停止后台任务与服务器）。

**P3**
21. README 全面重写（原文档描述的表结构与实现完全不符）。
22. `schema.sql` 改为由迁移脚本自动拼装，消除文档与实现漂移。
23. 依赖收敛：统一 JSON（Gson）、统一日志（JUL）、消除重复的 `new Gson()`。

---

## 8. 第二轮审计（SECOND PASS）发现的新问题

第一轮改造后重新从用户视角走查，又发现并修复了以下问题——
这些问题都是「只有真正跑起来才会暴露」的：

| # | 问题 | 严重度 | 影响 | 修复 |
| --- | --- | --- | --- | --- |
| 1 | `ClasspathResources` 在 Windows 上把 `file:` URL 的 `/D:/...` 直接交给 `Paths.get`，抛 `InvalidPathException` | **阻断启动** | 迁移脚本与注解路由双双扫描失败，服务起不来 | 增加 `toLocalPath()` 归一化盘符前缀 |
| 2 | WebSocket Origin 白名单把**空字符串** Origin 判为未授权 | **P0 功能** | 所有非浏览器客户端一连上就被关闭（`WebsocketNotConnected`） | 空 Origin 视为"非浏览器客户端"放行 |
| 3 | `LogoutHandler` 先 `removeSession()`（会关闭连接）再发回执 | **P0 功能** | 客户端永远收不到"登出成功" | 调整为「回执 → 清理 → 关闭连接」 |
| 4 | 同上去，回执发送在令牌作废**之前** | **P0 安全** | 客户端收到成功回执时旧令牌仍有效，存在可用窗口 | 令牌作废先于回执，使"成功"语义诚实 |
| 5 | 服务端读空闲超时上线后，控制台客户端**没有心跳** | P1 功能 | 挂机 2 分钟后被服务端断开 | `ClientMain` 增加心跳线程 |
| 6 | `StaticFileServer` 缺少 `.chat-head/.messages/.modal/.toast` 等样式 | P1 体验 | 右半屏聊天区与所有弹窗无样式 | 补齐 CSS |
| 7 | `web/index.html` 引用 `js/app.js` 但文件不存在 | P0 功能 | 前端 0 交互 | 完整实现并语法校验（`node --check`） |
| 8 | 未接 SLF4J provider，Java-WebSocket 内部日志被静默丢弃 | P3 可观测性 | 握手异常无日志可查 | 引入 `slf4j-jdk14` 桥接到 JUL |
| 9 | `ChatEndToEndTest` 中 `close()` 覆盖导致 `closeBlocking()` 递归 | 测试缺陷 | StackOverflow | 改为 `shutdown()` 调用 `super.closeBlocking()` |

---

## 9. 验证结果（实际执行）

| 项目 | 命令 | 结果 |
| --- | --- | --- |
| 编译 | `mvn -o compile` | ✅ 通过，无警告级错误 |
| 测试 | `mvn test` | ✅ **63 个测试全部通过**（单元 + 真实 MySQL 集成 + 端到端） |
| 打包 | `mvn package` | ✅ `java-socket-chat.jar` + `java-socket-chat-jar-with-dependencies.jar` |
| 前端语法 | `node --check web/js/app.js` | ✅ 通过 |
| 运行时（胖包） | 启动 jar 并访问 :19091 | ✅ 注册 **19** 个处理器（**jar 内扫描生效**）；`/`、`/js/app.js`、`/css/style.css` 均 200 且 MIME 正确（走 classpath 回退）；`/../config/chat.properties` → 404（穿越被拦）；DB 连接、迁移幂等、两端口监听均正常 |

### 端到端流程验证（真实 WebSocket + 真实 MySQL）

`ChatEndToEndTest` 覆盖并通过：

1. 注册 → 登录（口令哈希落库、令牌签发）
2. 好友申请 → 被申请方实时收到通知 → 拉取申请列表 → **同意** → 双向好友关系建立
3. 发消息 → 收到 `MSG_ACK`（含 `msgId`）→ 接收方实时收到同一 `msgId`
4. **直接查库断言消息已写入 MySQL**
5. 历史接口按游标返回该消息（等价于「刷新页面后仍在」）
6. 已读上报 → 会话列表未读数归零
7. 接收方离线时消息仍入库并计入未读，上线后可从历史读到
8. 未登录发消息被统一门禁拒绝（`UNAUTHENTICATED`）
9. 令牌可免密登录；**登出后令牌在数据库中被物理删除**，无法再登录

---

## 10. 遗留问题（未解决项）

### P0 — 无

### P1 — 无（阻断核心功能的问题均已修复）

### P2

1. **口令使用无盐 SHA-256**。为保持零额外依赖而有意保留，
   抗彩虹表能力弱于 BCrypt/Argon2。若安全等级要求更高，应替换 `PasswordUtil`。
   *（替换会使用户存量口令失效，需配套「旧哈希登录后透明升级」的兼容策略。）*
2. **多实例部署不支持广播跨进程**：在线状态与消息转发依赖 JVM 内
   `SessionManager`。多副本部署需要引入 Redis Pub/Sub 或消息队列。
   当前架构明确适用于单实例部署。
3. **`messages_archive` 未接入历史查询**：归档数据可写但读取路径未合并回
   `findHistory`。当前归档阈值默认 30 天、单批 500 条，短期内不影响使用；
   若要查询更早历史，需让 `findHistory` 在主表无结果时回查归档表。
4. **群管理能力有限**：可建群/列群/发消息，但没有退群、踢人、改群名、加群
   申请等成员管理操作（`group_members` 结构已支持，缺处理器）。

### P3

5. 前端为原生 JS 单文件（`web/js/app.js` 共 1582 行）。功能完整、无构建步骤，
   但进一步扩展时建议按视图/协议分层拆分。
6. 未接入 APM / 指标端点（当前以结构化日志观测为主）。
7. `ChatClient` 仅暴露 `receive(timeout)` 轮询接口，未提供事件回调风格 API。

---

## 11. 外部阻塞项（EXTERNAL BLOCKERS）

**无。** 本次改造不依赖任何外部凭据或付费服务：

* 数据库为本机 MySQL，凭据由使用者在本地 `config/chat.properties` 提供；
* 无第三方 API Key、无 OAuth、无对象存储、无支付渠道；
* 全部能力（含端到端测试）已在本地真实环境跑通。

唯一需要使用者自行提供的是**本地数据库口令**（已通过配置文件/环境变量/系统属性
三种方式支持，且不会进入版本库）。

---

## 12. 生产就绪度评分

| 维度 | 得分 | 说明 |
| --- | --- | --- |
| 前端 | 92 | 全功能可用、三态齐全、重连与心跳完善；单文件组织方式扣分 |
| 后端 | 90 | 双接入层共用处理器、路由层统一门禁/限流/异常兜底、优雅停机；集群广播缺失 |
| 数据库 | 93 | 11 表真实使用、幂等写入、游标分页、迁移版本化 + 校验和、冷归档 |
| 认证 | 90 | 令牌 + 滑动续期 + 登出作废 + 统一门禁；无盐哈希与无 MFA 扣分 |
| 存储 | 88 | 消息/关系/状态全部落库；归档未回读 |
| AI | — | 本项目不含 AI 能力，不适用 |
| 测试 | 90 | 63 个测试含真实 DB 集成与端到端；未接 CI 流水线 |
| 安全 | 88 | 密钥外置、越权拦截、限流、穿越防护；无盐哈希扣分 |

**总体生产就绪度：约 90 / 100**

结论：**核心功能已实现真实数据链路（Level 4–5），可实际部署与使用。**
剩余扣分项集中在「集群化」「慢哈希」「归档回读」三类增强性需求，
以及需要使用者自行决定的业务规则，均已在第 10、11 节明确列出。

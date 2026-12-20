# 轻语 · Java 多线程聊天室 1.4.0

一个面向桌面浏览器的单机即时通讯项目。界面采用独立的消息栏、联系人页、会话列表和聊天区，使用原创图形与本地头像。Java 服务向浏览器提供 WebSocket，并保留回环 TCP 命令行客户端。MySQL 保存用户、好友、私聊、群聊、会话偏好和发送回执。

**当前适合本机学习、演示和隔离验证。** 默认只监听回环地址，单个数据库只能配一个正在服务的应用进程。公开访问、跨主机原生连接、多实例共享在线用户、文件传输与音视频均未开放。多端登录采用新连接替换旧连接的策略。

## 先体验

Windows 已有可执行 JAR 时，双击 `tools\start-local.cmd`。体验包解压后直接双击同目录的 `start-local.cmd`。需要机器上已有 Java 11 或以上、Python 3.10 或以上和 Windows MySQL 8.0 的 `bin` 目录。默认寻找 `C:\Program Files\MySQL\MySQL Server 8.0\bin`，其他位置用 `CHAT_LAB_MYSQL_BIN` 指定。双窗口体验还需要本机 Chrome 和 Python Playwright。脚本不安装软件。

- 双窗口模式自动准备两个临时用户、十个示例会话和一组好友。已有内容是合成夹具，两端发出的新消息实际经过本次启动的 Java 服务和 MySQL。关闭两个窗口后自动停止并清理本次数据库。
- `tools\start-local.cmd --empty` 打开空白临时库。用两个不同浏览器配置文件或普通与隐私窗口各注册一个测试账号，在左上角加号中查找好友。双方同意后即可创建群聊。回到启动窗口按回车结束。默认浏览器下请使用独立测试配置，不勾选记住登录。
- `tools\start-local.cmd --check` 用无界面 Chrome 验证双向发信。`--empty --check` 验证空库与首页。不具备 Playwright 或 Chrome 时，普通双窗口启动会尝试改为打开空白页，双窗口自检会明确失败。
- 仅使用虚构内容。请正常关闭窗口，避免强行结束进程。若断电或进程被强杀，先确认本次临时 Java 和 MySQL 进程已退出，再检查启动信息 `Results` 指向的专属临时目录。不要清理其他数据目录。

## 从源码构建

需要 JDK 11 或更高版本及 Maven 3.9。可执行包名为 `target/java-socket-chat-jar-with-dependencies.jar`，包含依赖、前端和数据库迁移。另一个小 JAR 不含运行时依赖。需预先具备依赖时可离线打包，以下命令跳过测试，只用于生成文件。

```powershell
mvn -o -DskipTests package
.\tools\start-local.cmd
```

要隔离缓存并验证数据库路径，推荐从一个未产生旧 `target` 的干净源码目录运行以下命令。首次允许联网获取公开 Maven 依赖时才加 `--fetch`，以后去掉该参数即可离线复验。脚本传入独立 Maven 配置和缓存，按随机非默认端口在回环启动新 MySQL，核对实际目录后再执行测试。不会依赖已有 MySQL 服务或本地应用配置。

```powershell
$env:CHAT_LAB_MAVEN = Join-Path $env:TEMP 'qingyu-maven'
python -B .\tools\lab\isolated.py --fetch
python -B .\tools\lab\isolated.py
node --test .\tests\browser-model.test.mjs
```

Java 集成测试要求显式测试开关、非默认回环端口以及以 `_test` 结尾的专属库。单独执行普通 `mvn test` 会跳过依赖 MySQL 的用例。不要手工把测试开关指向常用数据库。Node 状态测试用 Node 22 以上，无需 npm 包。完整脚本与故障边界见 [隔离验证手册](tools/lab/README.md)。

## 使用自己的本机开发库

此路径会持久保存聊天记录，请与一次性体验区分。先检查 [配置样例](config/chat.properties.example)。只在私有环境设置连接串、数据库账号与口令，选用本机专属测试库。不要把口令写到命令行、文档或 Git。配置文件可从样例复制到已忽略的 `config/chat.properties`，样例默认使用 `chat_app` 并开启校验模式。开发者须提前为实际账号分配所需权限，程序不会创建数据库账号或自动授权。

```powershell
$jar = '.\target\java-socket-chat-jar-with-dependencies.jar'
java -jar $jar --init-db
if ($LASTEXITCODE) { throw '初始化失败' }
java -jar $jar --verify-db
if ($LASTEXITCODE) { throw '核对失败' }
java '-Dchat.db.verifyOnly=true' -jar $jar serve
```

首次初始化使用单独的建库与迁移账号，完成后切换到只具备目标库日常读写权限的应用账号。`--init-db` 创建目标库并执行迁移。指定现有库时它也可能升级结构，**旧库请先阅读下一节**。只在日志出现 `READY schema=V14` 后访问 [本机首页](http://127.0.0.1:8090/)。默认 HTTP 8090、WebSocket 18089、原生 TCP 18088。可关闭 TCP。`--verify-db` 仅核对，不启动聊天服务。`serve` 在没有显式配置时会对已存在的库执行待办迁移，维护窗口以外请设 `chat.db.verifyOnly=true`。

配置按 JVM 属性、环境变量、`-Dchat.config`、`CHAT_CONFIG_PATH`、`config/chat.properties`、旧版 `config/db.properties` 和内置值顺序解析。`-Dchat.config.disableFiles=true` 禁用文件来源。环境变量将键名全部转为大写，把点和连字符改成下划线，驼峰处不加下划线。例如 `CHAT_DB_URL`、`CHAT_DB_USER`、`CHAT_DB_PASSWORD`、`CHAT_DB_VERIFYONLY` 和 `CHAT_SERVER_WS_PORT`。不要使用 root 作为持久应用账号。数据库、JVM 与 JDBC 使用一致的时区，避免历史时间错位。

## 升级、备份和回退

1. 停止旧版所有写入，包括维护任务。保存旧版程序与静态资源，在隔离环境验证数据库一致性备份确实可恢复，覆盖消息、归档、回执、成员、版本表与自增位置。存在新写入时须另做增量对账。不要让两代写入者共用一个库。
2. `src/main/resources/db/migration` 是结构来源。`db/schema.sql` 已停用，主动返回错误以免误用旧脚本。当前迁移序列为 V1、V5 至 V14。版本号 2–4 不在历史清单中。无版本、缺摘要或手工改过结构的存量库先对照备份和脚本，不要手填摘要跳过检查。
3. 在恢复副本用 `java -jar $jar --migrate` 演练。核对 `SCHEMA_OK V14` 和退出码，再执行 `java -jar $jar --verify-db`。MySQL DDL 可能独立提交，失败时保留现场，检查固定的阶段、检查项和数据库错误号。已识别的完整步骤可重试，冲突或未识别的状态先查明原因。
4. V11 增加摘要登录凭据、分类型偏好、群阅读位置和建群凭据。旧登录令牌不再被接受，用户需重新登录，旧凭据表应在备份保留策略明确后单独受控退役。V12 从冷热表回填发送凭据，同一发送者的同键冲突会中止迁移。V13 移除旧的全局发送键唯一约束，V14 增加好友申请附言。
5. `--verify-db` 还会在一致性快照中核对冷热主键交集、消息与回执、双方好友关系和群主成员资格等。全量扫描需安排维护时间。日常启动只做版本、必要结构和自增位置等检查。
6. 发布前重新核对同号私群、未读、断线补拉、旧消息、好友、登录和归档。回退应优先使用兼容当前结构、保持授权约束的修复版本。必须退至旧结构时，冻结写入，单独保留升级后的变化，恢复完整备份到隔离库，逐项核对后再决定切换。应用源码反向补丁不会还原数据库。旧版不能直接接管 V13 以后的新数据。

## 聊天操作与边界

- 账号为 1–20 位字母、数字或下划线。注册后需另行登录。默认最少 6 位、最多 64 位密码。新密码使用带随机盐的 PBKDF2，旧摘要登录成功后有条件地升级。记住登录由用户勾选，恢复时轮换凭据。主动退出会请求撤销该账号的全部记住登录，若撤销结果未知会明确提示。
- 左侧可搜索账号、昵称与群名，筛选未读，切换联系人。右键会话可置顶、免打扰或隐藏。在设置中恢复隐藏会话。免打扰保留会话未读提示。删除好友保留私聊历史。服务端允许向其他存在的用户发送私聊，好友关系不充当收件许可。
- 创建群聊可选择 1–50 位好友。服务端验证规范化后的账号集合与成员写入结果。每次读群、发群消息、查看成员和修改群偏好都以当前成员资格为准。现成员可读已有群历史，未实施按入群时段截取。群未读按成员记录。
- `Ctrl+K` 搜会话，`Ctrl+F` 搜当前已加载的聊天记录，可继续载入更早记录。Enter 发送、Shift+Enter 换行，可在设置中切到 Ctrl+Enter 发送。桌面可拖动输入区分隔线，双击还原。引用作为可见的纯文本前缀，计入每条 4000 个 UTF-16 单元上限。
- 正文只进入当前页内存和服务端历史。切换会话保留草稿，刷新、换号、退出或失去群权限可能清除未提交文本。浏览器本地保存主题、按键偏好、上次账号和用户选择保留的登录令牌。标签页临时存储仅记录待核实的操作编号，关闭标签后不保证保留。公共电脑勿勾选记住登录。
- 发送确认表示服务器已保存。在线推送可能迟到或丢失，最终以授权历史和发送编号核对。未收到确认时点气泡旁的待核实按钮。刷新后可从列表中的提醒再次查询。查询无结果时先核对记录，避免另发一份。建群回执丢失时优先点“核实建群结果”。若填回原名单，将使用原创建编号。

## 命令行与服务边界

```powershell
java -cp .\target\java-socket-chat-jar-with-dependencies.jar com.chat.client.ClientMain
```

交互式控制台输入 `register 账号 昵称` 或 `login 账号`，再按提示隐藏输入口令。没有系统控制台时采用管道模式，按程序显示的格式输入，仅供隔离脚本使用，勿在会回显的终端输入真实口令。可用 `friends`、`send 账号 正文`、`group 群号 正文`、`history 账号`、`ghistory 群号`、`status 发送编号`、`logout` 和 `quit`。退出程序与撤销登录是两件事。

HTTP 默认优先读取工作目录 `web/`，再读 JAR 内资源。运行发布包时避免工作目录混入旧前端。`/runtime.js` 由内置服务动态下发 WebSocket 端口。独立静态托管需要提供对应脚本。在可信反向代理后使用 HTTPS 时页面连接同源 `wss://当前主机/ws`，代理需转发升级、保留 Origin 和设置证书及安全响应头，服务端配置准确的 `chat.security.allowedOrigins`。默认只接受本机页面来源。代理会把来源汇集到回环地址，正式开放前还需单独验证代理限流、TLS、移动真机和负载。不要转发原生对象流到公网。

开启 `chat.server.sampleSeconds` 可观察 `TRAFFIC`。停止接入后查看 `DRAINING`、`DRAIN_TIMEOUT`、`STOPPED` 或 `STOP_UNRESOLVED`。超时、尚有处理器或写队列时先查回执和历史，禁止盲重发。自动归档默认关闭，启用后每小时一批，只处理早于阈值的已读私聊。容量预算、历史恢复、归档对账应通过后再启用。

## 代码位置

| 位置 | 职责 |
|---|---|
| `src/main/java/com/chat/server` | 生命周期、单连接身份、路由、限流、回执、维护和排空 |
| `src/main/java/com/chat/websocket` | WebSocket 文本协议、Origin 校验、静态资源 |
| `src/main/java/com/chat/client` 与 `protocol` | 本机 TCP 终端、对象过滤、帧与字段契约 |
| `src/main/java/com/chat/dao` 与 `db` | MySQL 事务、连接池、授权范围、迁移与对账 |
| `web/js/model.js`、`app.js`、`panels.js`、`view.js` | 时间线、连接、主界面、弹窗与绘制 |
| `src/test`、`tests`、`tools/lab` | Java、Node 与独立进程回归 |

旧版 `PROJECT_AUDIT.md` 为历史记录。复验请使用当前代码、命令及测试结果。

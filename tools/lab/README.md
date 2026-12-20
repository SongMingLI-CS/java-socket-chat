# 轻语隔离验证手册

## 范围

脚本面向 Windows。使用已安装的 Python 3.10+、JDK 11+、MySQL 8.0 的 `mysqld.exe`、`mysql.exe`、`mysqladmin.exe`，恢复演练还使用同目录的 `mysqldump.exe`。构建需要 Maven 3.9，浏览器组需要 Python Playwright 和 Chrome，前端模型测试需要 Node 22+。只用临时数据和进程，脚本不安装软件，不操作 Windows 服务。MySQL 默认目录可用 `CHAT_LAB_MYSQL_BIN` 指定。

每次调用在系统临时目录下创建独立的 `qingyu-*` 工作目录。可把 `CHAT_LAB_OUTPUT` 指向已存在的专用输出目录。脚本打印的 `Results` 路径包含结果 JSON、脱敏构建摘要、应用诊断或合成场景截图。临时 MySQL 的数据和初始化文件在正常退出时清理。请勿把此目录用作长期存储。异常终止后先核实本次进程与独立目录，再做清理。

`isolated.py` 不接受外部服务地址，使用新建的回环实例、随机非默认端口、独立临时口令、独立配置和专用测试库。连接后会核对 `@@datadir`。请保留 Python 断言，禁用 `-O`。本地脚本用于测试，不要把临时库、服务端原始日志、测试报告原文或浏览器配置文件放进交付包。

## 执行

在仓库根目录打开 PowerShell。先选择独立缓存。依赖尚未缓存且允许访问公开 Maven 仓库时，首次给 `isolated.py` 加 `--fetch`。之后以下命令可离线执行。

```powershell
$env:CHAT_LAB_MAVEN = Join-Path $env:TEMP 'qingyu-maven'
python -B .\tools\lab\isolated.py
if ($LASTEXITCODE) { throw 'Java 构建或测试未通过' }
node --test .\tests\browser-model.test.mjs
if ($LASTEXITCODE) { throw '浏览器模型未通过' }
foreach ($suite in 'migration_flow','restore','readiness','flow','recovery','faults','interop','showcase','lifecycle','extended','scale') {
    python -B ".\tools\lab\$suite.py"
    if ($LASTEXITCODE) { throw "$suite 未通过" }
}
.\tools\start-local.cmd --check
if ($LASTEXITCODE) { throw '双窗口体验未通过' }
.\tools\start-local.cmd --empty --check
if ($LASTEXITCODE) { throw '空白体验未通过' }
```

启动其他组前先等待 Maven 完成。不要在 JAR 重建期间对同一路径运行旧实例。所有浏览器组从包内读取页面。只验证代码中的计数与断言，不用一个通过标志代替对原始计数的核对。网页响应暂时被保留或跳过的用例使用浏览器里的测试钩子，真实数据库语句仍在本次隔离实例执行。`scale.py` 与 `extended.py` 涉及计时，建议分开执行，避开并行构建和其他负载。

| 脚本 | 核对内容 |
|---|---|
| `isolated.py` | Maven verify、真实 MySQL、DAO、TCP、WS、登录轮换、慢端、队列与连接池。`check` 参数只检查临时数据库 |
| `migration_flow.py` | 空库、V10 升级、并发与断点、索引与摘要、冷热表、好友和群数据、端口与配置失败 |
| `restore.py` | 备份合成 V10，恢复到空库后独立升级，对比 V14 逻辑备份和再次恢复的行集、回执与自增位置。备份只在内存中处理 |
| `readiness.py` | 在临时副本去掉一个处理器、网页脚本或迁移文件，检查程序拒绝就绪。独立 CRUD 账号实测校验、注册、审批与发送 |
| `flow.py` | 两个浏览器上下文，从注册、好友、私群聊天到隐藏、恢复、搜索与退出 |
| `recovery.py` | 刷新后核对发送与建群结果，确认没有额外写入，确认编号仍可找回 |
| `faults.py` | 受控触发器使登录、撤销、好友、群成员或回执写入失败，验证事务、重试与重启 |
| `interop.py` | 原生客户端管道输入与浏览器互发、JSON 字面量、命令行退出、资格查询中断和迟到摘要 |
| `showcase.py` | 真实交互搭配预置合成历史，检查五档浏览器视口、深色、快捷键、选人和引用，生成示例截图 |
| `lifecycle.py` | 用隔离事务延迟写入，分别检验充足和过短的排空预算，再启动并核对消息与回执 |
| `extended.py` | 私群同号、错序、重复、71 条离线加 1 条实时、角标和滚动、超时、撤权、跨标签恢复 |
| `scale.py` | 0/16/128 好友的请求与语句数、2/8/16/50 个在线接收端的确认和在线推送样本。需开启 MySQL performance_schema |
| `demo.py` | 双会话临时体验或空白库。`--check` 运行自检 |

## 观察与判定

- 所有 Java 集成用例应实际执行，检查失败、错误和跳过。普通 Maven 测试与隔离脚本的数据库开关不同。
- 客户端回执、接收者气泡、授权历史与库内合成主键集合一致。超时情况下允许提交结果未知，重启后必须可核对。恢复阶段不允许静默重复发送。
- 上线前另需可信 HTTPS/WSS 代理、数据库备份恢复演练、真实手机键盘与后台切换，以及生产等价负载和磁盘预算。浏览器尺寸模拟、短时本机采样和单 JVM 测试均不能证明这些结论。
- 故障时先看退出码和固定诊断阶段。不要粘贴数据库连接串、口令、令牌、消息正文或完整系统环境。

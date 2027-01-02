# MiniHarness 架构重构、AgentScope 2.1 落地与 2C4G 性能优化实录

> **记录日期**：2026-12-30 ｜ **主应用**：[app/feishubot](../app/feishubot/pom.xml) ｜ **目标环境**：腾讯云 2C4G（OpenCloudOS 9.4 x86_64，TencentKonaJDK 21.0.12）

本文按时间顺序完整记录 `MiniHarness` 从“每轮重建 Agent + 零散 JSON 文件 + 混杂分布式练习包”演进为“**Java 21 + Spring Boot 4.1 + AgentScope 2.1.0-beta2 + 单库 SQLite WAL + 腾讯云 2C4G 实测常驻 ~202 MiB**”的每一步决策、源码机制、实测数据与避坑记录。

---

## 一、重构前诊断与目标拆解

改造前检查 [app/feishubot](../app/feishubot/pom.xml) 存在 6 个核心短板：

1. **无关重依赖拖累体积与内存**：主应用混入了分布式练习包（`mq`、`pricesync`、`task`、`delivery`），引入 `rocketmq-client`、`mysql-connector-j`、`mybatis-plus-spring-boot4-starter`、`HikariCP` 等 18 个冗余 JAR，且默认连 `127.0.0.1:13306` MySQL。
2. **每轮重建 Agent 与 Toolkit（R-001）**：[AgentFactory](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AgentFactory.java) 每次消息都要反射扫描注册工具并新建 `ReActAgent`，[AiReplyService](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AiReplyService.java) 用完即 `close()`；不同虚拟线程对同一 `chatId` 并发进入时，两个独立 `ReActAgent` 不共享 `AgentBase.callGates`，存在历史覆盖与串味风险。
3. **零散文件持久化与全量扫描**：会话状态用 `JsonFileAgentStateStore`（无版本乐观锁）、监控事件按天写 JSONL 每次查询全量读取、定时任务用整文件覆写 `scheduled-tasks.json`、记忆队列按文件散落，且无飞书 `message_id` 幂等去重。
4. **只用到了 AgentScope 2.1 的皮毛**：依赖里已经拉入了 `agentscope-harness:2.1.0-beta2`，却未接入 `LocalSessionTurnGate`、`ToolResultEvictionMiddleware`、`CompactionMiddleware`、`RepeatedFailureGuard` 与 `AgentStateStore` 乐观锁。
5. **日志明文刷屏与安全边界缺失**：[FeishuBotListener](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/messaging/FeishuBotListener.java) 和 [ModelRequestLogMiddleware](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/monitor/ModelRequestLogMiddleware.java) 将用户私聊全文和模型请求完整打进 `INFO` 日志；缺少 `open_id` 白名单与 systemd 加密凭据对接。
6. **量化能力未收口为正式工具**：[QuantResearch](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/tool/QuantResearch.java) 仅作独立 CLI，未封装成只读 `@Tool` 接入主 Agent。

---

## 二、分步实施记录（Step 1 – Step 7）

### Step 1：剥离分布式练习模块与重中间件依赖
- 将 `mq`、`pricesync`、`task`、`delivery` 与 `business/SmsNoticeExampleTest` 迁出至 `advancedJava/jdk17` 的 `com.advancedjava.distributed.*`（114/114 离线测试通过）。
- 从 [app/feishubot/pom.xml](../app/feishubot/pom.xml) 删除 `spring-boot-starter-jdbc`、`mybatis-plus-spring-boot4-starter`、`mysql-connector-j`、`rocketmq-client`，清理 `application.properties` 硬编码 MySQL 配置。
- **效果**：Fat JAR 内依赖从 **131 个（97.6 MB）降至 113 个（91.4 MB）**，零 `rocketmq / mysql / mybatis / hikari`，直接复用 `agentscope-harness` 已传递引入的 `sqlite-jdbc:3.53.2.0`。

### Step 2：落地单库 SQLite WAL 统一持久化层
新增 `persistence` 包，将所有运行态收口至单文件 `miniharness.db`（四份画像 `AGENTS.md / SOUL.md / USER.md / MEMORY.md` 仍保留可读 Markdown 文件便于直接编辑）：

| 表名 | 对应类 | 核心优化与机制 |
|---|---|---|
| `agent_states` | [SqliteAgentStateStore](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/persistence/SqliteAgentStateStore.java) | 实现 AgentScope 2.1 `supportsVersioning() = true`、`getVersioned`、`saveIfVersion`（严格遵守 `expectedVersion=0` 建行/迁移行语义与 `UNVERSIONED=-1` 冲突返回）；首次访问旧会话时自动兼容迁移 `JsonFileAgentStateStore`（按 Base64URL 精确解码 `safeSegment`，满足 R-001 A6） |
| `agent_events` | [AgentEventStore](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/monitor/AgentEventStore.java) | 高频流式分片（`TextBlockDeltaEvent` 等）仅推 SSE 内存总线、不落盘；结构化事件经有界队列（4096）后台线程按批（最多 64 条或 200ms）单事务 `executeBatch()` 落库；建 `trace_id`/`session_id`/`parent_session_id`/`ts_epoch_ms` 索引替代 JSONL 全盘扫描，默认保留 14 天自动清理 |
| `feishu_dedup` | [FeishuMessageDedupStore](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/messaging/FeishuMessageDedupStore.java) | 主键唯一约束 `INSERT OR IGNORE` 原子认领 `message_id`，防止飞书 WebSocket 重连重投或并发派发造成重复回复，默认保留 7 天自动清理 |
| `scheduled_tasks` | [ScheduledTaskStore](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/schedule/ScheduledTaskStore.java) | 单行 UPSERT 替代整文件覆写，启动空表时自动兼容导入历史 `scheduled-tasks.json` |
| `memory_evolution_queue` | [MemoryEvolution](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/MemoryEvolution.java) | 替代散落 pending JSON 文件，更新 Markdown 成功后再批量事务删除队列记录，失败自动保留重试 |

**[SqliteDatabase](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/persistence/SqliteDatabase.java) 关键调优**：
- **PRAGMA 组合**：`journal_mode=WAL`、`synchronous=NORMAL`、`busy_timeout=5000`、`temp_store=MEMORY`、`cache_size=-8192`（约 8 MiB 页缓存）、`foreign_keys=ON`。
- **读写分离连接模型**：1 条写连接配 `ReentrantLock` 串行写 + 4 条只读连接（`PRAGMA query_only=ON`）放 `ArrayBlockingQueue`。在 WAL 模式下读写完全并发，且不引入 HikariCP 额外内存开销。
- **`BEGIN IMMEDIATE` 事务**：多语句/批量写显式用 `BEGIN IMMEDIATE` 提前拿写锁，避免 SQLite 默认 `DEFERRED` 事务在读升写时绕过 `busy_timeout` 直接抛 `SQLITE_BUSY`。
- **优雅停机**：关闭时先排空读连接，再执行 `PRAGMA wal_checkpoint(TRUNCATE)` 回收 WAL 文件。

### Step 3：重构 Agent 生命周期与 AgentScope 2.1 中间件链（解决 R-001）
从“每轮 `new Toolkit + new ReActAgent + close`”改为 **“按 `(botId, EntryKind)` 复用长生命周期 `ReActAgent`”**：

1. **双入口工具箱硬隔离（[AgentFactory](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AgentFactory.java)）**：
   - `EntryKind.CHAT`：注册文件沙箱（`read/write/edit`）、联网（`web_search/web_fetch`）、子 Agent（`spawn_agent`）、定时管理（`schedule_task/stop_task`）、量化回测（`quant_backtest`）、工具查询（`list_tools`）共 10 个工具。
   - `EntryKind.SCHEDULED`：结构上**不注册** `schedule_task`、`stop_task` 与 `quant_backtest`（共 7 个工具），从根源阻断定时任务递归建任务（R-001 A4）。
2. **每轮动态画像注入（[WorkspacePromptMiddleware](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/WorkspacePromptMiddleware.java)）**：
   - 实现 AgentScope 2.1 `MiddlewareBase.onSystemPrompt`（`ExtensionPoint.ON_SYSTEM_PROMPT`，`order=-100`）。核对 `ReActAgent.seedSystemMsg` 源码确认每轮调用都会重新执行该扩展点。
   - 每轮从 `RuntimeContext` 读取由应用侧写入的不可伪造 `ChatTarget(botId, chatId)`，实时拉取该会话最新四份 Markdown，既复用 Agent 又支持两轮间资料热更新且跨会话零串味（R-001 A1/A3）。
   - [AgentWorkspace](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AgentWorkspace.java) 用 `ReentrantReadWriteLock` 替代 `synchronized`，并缓存默认 classpath 模板，多会话并发读互不阻塞。
3. **无状态定时工具（[ScheduleTaskTool](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/schedule/ScheduleTaskTool.java)）**：
   - 从每轮 `new ScheduleTaskTool(scheduler, botId, chatId, ...)` 升级为 Spring 单例 Bean；工具方法直接声明 `RuntimeContext context` 参数（AgentScope 自动注入），从中读取可信 `ChatTarget`，杜绝模型幻觉窜改投递会话。
4. **显式接入 AgentScope 2.1 Harness 核心中间件**：
   - `ToolResultEvictionMiddleware`（阈值 16,000 字符、预览 1,500 字符，复用 `FeishuTools.filesystem()` 沙箱卸载到 `.evicted-tool-results`，排除 `read`/`list_tools` 防循环重读）。
   - `CompactionMiddleware`（`triggerMessages=40`, `keepMessages=12`, `flushBeforeCompact=false`, `memoryEnabled=false`，配 `LearnedContextWindows` 动态感知模型上下文溢出窗口；长期记忆仍由自有 `MemoryEvolution` 负责）。
   - `RepeatedFailureGuard`（同一工具连续失败时自动注入纠偏提醒，避免死循环烧 Token）。
   - `ConflictPolicy.APPEND_MERGE`：配合 `SqliteAgentStateStore` 乐观锁版本号，兜底状态写冲突。
5. **同会话排队串行与防堆积（[SessionTurnCoordinator](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/SessionTurnCoordinator.java)）**：
   - 底层直接复用 AgentScope 2.1 `LocalSessionTurnGate`（每个 `sessionKey` 独立公平 `Semaphore(1, true)` + 引用计数自动驱逐，避免 `ConcurrentHashMap` 泄漏）。
   - 外层叠加单会话并发+排队上限（默认 `maxPending=4`）、等待超时（默认 `90s`）与停机拒入，返回 Java 21 `sealed interface AcquireResult`（`Acquired / QueueFull / TimedOut / ShuttingDown`），在 [AiReplyService](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AiReplyService.java) 用穷尽模式匹配 `switch` 处理（R-001 A2）。
6. **在途排空优雅停机**：
   - `FeishuBotListener.stop()` 先关 WebSocket 再等待虚拟线程完成（最长 30s）；`AiReplyService.close()` 使用 `Phaser` 排空所有在途模型调用后再交由 `AgentFactory.close()` 幂等关闭每个复用 Agent 恰好一次（R-001 A5），最后 `AgentEventStore.close()` 刷盘、`SqliteDatabase.close()` 执行 `wal_checkpoint(TRUNCATE)`。

### Step 4：飞书安全边界、加密凭据绑定与 R-004 量化只读 Tool
- **云端加密凭据直读（[AppCredentials](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/messaging/AppCredentials.java)）**：支持直接读取 systemd `LoadCredentialEncrypted=quant-feishu` 挂载的 JSON，并执行 `SHA-256(app|chat|owner) == bound` 强校验（防篡改），磁盘全程零明文飞书密钥。
- **自动白名单（[FeishuAccessGuard](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/messaging/FeishuAccessGuard.java)）**：优先读 `feishu.allowed-open-ids` / `FEISHU_ALLOWED_OPEN_IDS`，未显式配置时自动回退绑定凭据里的 `ownerOpenId`。
- **日志脱敏（[LogSanitizer](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/monitor/LogSanitizer.java)）**：`INFO` 日志只打掩码 ID、字符长度与耗时，正则屏蔽 `Bearer / sk- / cli_ / api_key / secret`，私聊预览与模型完整消息体降级到 `DEBUG`。
- **量化只读工具（[QuantResearchTool](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/tool/QuantResearchTool.java)）**：
  - 注册为 `@Tool(name = "quant_backtest", readOnly = true)`，仅支持 4 只公开 ETF × 4 类策略，无实盘账户与交易权限。
  - 云端路径使用 Java 21 原生 `SocketChannel.open(StandardProtocolFamily.UNIX)` 直连 `/run/quant-idea.sock`（复用现有 `quant-idea@.service` 沙箱与 OpenCode Go `deepseek-v4.1-flash-fast`，结果照旧落盘 `/var/lib/quant-research-ideas` 并在策略管理面板展示）。
  - 精确解析 `research.ideas` 返回的 `title / start / end / capital / strategy.{final,gain,drawdown,trades,costs} / hold.{...}`，不支持或异常时如实返回 `ToolResultBlock.error`，绝不伪造结果。
- **统一模型配置（[ModelConfig](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/config/ModelConfig.java) & [AiConfig](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AiConfig.java)）**：支持 `ARENA_LLM_*`（OpenCode Go 自动附加 `User-Agent: opencode/1.0` 与 `x-opencode-session` 请求头防 403）、`MINIHARNESS_*` 与本地 properties 文件。

### Step 5：Java 21 与 Spring Boot 4.1 深度语法与并发实践清单

| 技术特性 | 落地位置 | 工程价值 |
|---|---|---|
| **Java 21 虚拟线程** | `spring.threads.virtual.enabled=true` + `FeishuBotListener` `newThreadPerTaskExecutor` | 高并发等待 LLM/HTTP 时不占 OS 线程栈（云端实测常驻仅 24–31 线程） |
| **反 Pinning 锁选型** | `SqliteDatabase`、`AgentWorkspace`、`BotTaskScheduler`、`FeishuTools` 全部用 `ReentrantLock` / `ReentrantReadWriteLock` 替代 `synchronized` | 防止虚拟线程在持有锁做 I/O 时 pinning 载体线程（JDK 21 关键并发陷阱） |
| **`sealed interface` + `record` + 模式匹配 `switch`** | `SessionTurnCoordinator.AcquireResult`、`QuantResearchTool.BacktestOutcome`、`AgentEventStore` 事件分发 | 编译期穷尽检查所有分支，消除魔法字符串和脆弱 `if-else` 链 |
| **Java 21 Unix Domain Socket** | `QuantResearchTool.invokeUnixSocket`（`StandardProtocolFamily.UNIX` + `UnixDomainSocketAddress`） | 零第三方依赖、跨语言与 Python `quant-idea@.service` 进程隔离通信 |
| **Spring Boot 4 `jarmode=tools extract` + AppCDS** | [deploy-tenchcloud.sh](../deploy/deploy-tenchcloud.sh) | 解包消除嵌套 JAR 解压开销 + 共享类数据归档，启动速度接近翻倍 |

---

## 三、测试与性能实测记录

### 1. 离线单元、并发与故障测试（19/19 通过）
执行命令：`mvn -o clean verify`（总耗时 1.8s，零真实飞书、零付费模型调用）：

| 测试类 | 用例数 | 覆盖要点 |
|---|---|---|
| [AgentLifecycleAcceptanceTest](../app/feishubot/src/test/java/com/chinazhouwy/feishubot/bot/AgentLifecycleAcceptanceTest.java) | 8 | R-001 **A1**（双会话屏障并发隔离提示词与定时目标）、**A2**（同会话排队至首轮落库后再调模型）、**A3**（两轮间画像热更新不重建 Agent）、**A4**（定时入口隐藏管理工具并隔离历史）、**A5**（首轮 503 后恢复 + 停机幂等关闭）、**A6**（旧 JSON 目录按 Base64URL 无损迁入 SQLite）、排队上限与超时保护、`ToolResultEvictionMiddleware` 超大输出自动卸载到工作区 |
| [SqlitePersistenceTest](../app/feishubot/src/test/java/com/chinazhouwy/feishubot/persistence/SqlitePersistenceTest.java) | 5 | 乐观锁 CAS 版本递增与冲突拒绝、16 虚拟线程并发 WAL 读写零 `SQLITE_BUSY`、监控事件索引查询/密钥脱敏/过期裁剪、定时任务旧 JSON 迁移与重启停用保持、SQLite 记忆整理队列端到端 |
| [FeishuGatewayAndQuantTest](../app/feishubot/src/test/java/com/chinazhouwy/feishubot/messaging/FeishuGatewayAndQuantTest.java) | 6 | 16 虚拟线程 `message_id` 去重竞态仅 1 次胜出、白名单守卫、`LogSanitizer` 脱敏、量化工具护栏与真实 Java 21 Unix Domain Socket 端到端、`FeishuBotListener` 离线拦截未授权与重投、`AppCredentials` systemd `bound` SHA-256 校验与篡改拒绝 |

### 2. JVM 启动耗时与内存（RSS）实测对比

#### A. 本机 Mac（OpenJDK 25.0.2，`--feishu.ws.enabled=false`）
| 方案 | Spring 启动耗时（进程总耗时） | 启动后 RSS | HTTP 预热后 RSS | OS 线程数 |
|---|---:|---:|---:|---:|
| 基线：默认 Fat JAR（默认 GC/堆） | 2.455s（2.934s） | 219 MiB | 221 MiB | 41 |
| 优化：解包 + AppCDS（56M）+ `-Xms64m -Xmx256m -XX:MaxMetaspaceSize=160m -XX:+UseSerialGC` | **1.154s（1.301s，-53.0%）** | **186 MiB** | **188 MiB** | **27** |

#### B. 腾讯云 2C4G 实机（OpenCloudOS 9.4 x86_64，TencentKonaJDK 21.0.12）
| 场景 | Spring 启动耗时（进程总耗时） | 内存占用（RSS / cgroup） | OS 线程 / Tasks | 备注 |
|---|---:|---:|---:|---|
| 离线基准：Fat JAR（默认 GC/堆） | 4.606s（5.743s） | 210 MiB | 31 | `--feishu.ws.enabled=false` |
| 离线基准：解包 + AppCDS（58M）+ 限堆 SerialGC | **2.384s（2.856s，-48.2%）** | **181 MiB** | **24** | `--feishu.ws.enabled=false` |
| 线上真实服（AppCDS 路径失效回退对比） | 5.394s（6.094s） | 219.4 MiB（峰值 224.0M） | 33 | 含真实飞书 WebSocket 握手 |
| **线上真实服（修正路径后 AppCDS 生效）** | **2.837s（3.431s，-47.4%）** | **201.7 MiB（峰值 202.1M，0B swap）** | **31** | `Root WebApplicationContext` 初始化 `1832ms → 895ms`（-51.1%）；整机仍剩 **1.7 GiB** 可用内存 |

### 3. 实测中抓到的 3 个真实工程坑（及修复）
1. **旧 JSON 目录编码差异（A6 测试当场捕获）**：`JsonFileAgentStateStore` 对包含冒号的 `main:chat_legacy` 使用无填充 `Base64.getUrlEncoder().withoutPadding()` 编码目录名，而非 URL percent-encoding。核对源码后将 `SqliteAgentStateStore.safeSegment/decodeSegment` 对齐，A6 立即通过。
2. **AppCDS 训练绝对路径绑定（云端实测捕获）**：先在 `/opt/miniharness-feishubot.new` 训练 `application.jsa` 再 `mv` 成 `/opt/miniharness-feishubot`，JVM 启动会因路径变化跳过共享归档（`Required classpath entry does not exist`）。改为先切目录至最终路径 `/opt/miniharness-feishubot` 再训练，零告警加载，线上启动立省 2.55 秒。
3. **systemd 优雅停机退出码**：Java 收到 `SIGTERM` 优雅完成所有 `@PreDestroy` 后退出码为 `143`（`128+15`），需在 unit 中声明 `SuccessExitStatus=143` 避免被 systemd 标记为 `failed`。
4. **飞书纯文本不渲染 Markdown（实机飞书对话捕获）**：原 `FeishuSender` 发送 `msgType="text"` 导致 `**加粗**`、`` `代码` `` 与 Markdown 表格全露原始符号；已升级为飞书 **Card JSON 2.0（`interactive` + `schema: "2.0"` + `markdown`）** 并自动修正 LLM 输出的 `**标题 **` 多余空格，同时补齐 `list_tasks`、`quant_strategies`（直连 `127.0.0.1:8765/api/research`）和 `onP2MessageReadV1` 静默处理，线上实测飞书接口返回 `code=0, msg=success`。

---

## 四、云端部署与防冲突运维手册

- **部署单元**：[deploy/miniharness-feishubot.service](../deploy/miniharness-feishubot.service) 已配置 `Conflicts=quant-feishu.service`，由 systemd 强制保证同一时刻最多只有 1 个飞书 WebSocket 客户端在线，杜绝同 App Key 抢占丢消息。
- **一键部署**：`bash deploy/deploy-tenchcloud.sh tenchCloud`（自动上传 JAR → 解包 → 固定路径训练 AppCDS → 停 `quant-feishu.service` → 启 `miniharness-feishubot.service`）。
- **一键回滚至 Python 版**：`bash deploy/rollback-to-python.sh tenchCloud`。
- **本机查看云端监控页**：`ssh -N -L 8080:127.0.0.1:8080 tenchCloud`，浏览器打开 `http://127.0.0.1:8080/monitor.html`。

---

## 五、面试深挖追问（结合本次真实代码）

1. **为什么把 `ReActAgent` 从“每轮新建”改成“按 `(botId, EntryKind)` 复用”后不会串会话？**
   答：会话级可变数据全部下沉到按调用创建的 `RuntimeContext`：状态加载键取 `context.getSessionId()`，每轮画像由 `WorkspacePromptMiddleware.onSystemPrompt` 按 `context.get(ChatTarget.class)` 实时读取，定时工具参数也从 `RuntimeContext` 读取而非绑在字段上；同时定时入口与聊天入口各自独立 `Toolkit`，在结构层面实现权限隔离。
2. **为什么 SQLite 在 Java 21 虚拟线程下要用单写连接 + `ReentrantLock` + `BEGIN IMMEDIATE`，而不用 `synchronized` 或大连接池？**
   答：SQLite 是文件级单写者锁，多线程同时开启默认 `DEFERRED` 事务在读升写阶段会直接抛 `SQLITE_BUSY`；在 JVM 内用 `ReentrantLock` 串行化写操作既消除了无意义的锁争用，又避免 JDK 21 下 `synchronized` 块内执行 I/O 触发虚拟线程 pinning；WAL 模式下配 4 条 `query_only` 读连接即可实现读写并发。
3. **为什么不把 `TextBlockDeltaEvent` 等高频流式事件也写入 SQLite？**
   答：一次模型回复可能产生数百个 token delta 事件，逐条落盘会制造数十倍写放大，而监控排查只需完整的 `MODEL_CALL_DETAIL` / `TOOL_CALL_DETAIL` 与生命周期节点事件；将高频 delta 留在内存 SSE 总线、低频结构化事件经有界队列异步批量单事务刷盘，既保留实时流式观测又把写 I/O 压到极致。
4. **`LocalSessionTurnGate` 已经对同 `sessionKey` 排队了，为什么 `SqliteAgentStateStore` 还要实现 `getVersioned` / `saveIfVersion` 乐观锁？**
   答：门控是单 JVM 内存态防护，无法覆盖意外多进程访问、后台迁移或未来水平扩展场景；存储层乐观锁（CAS 版本号 + `ConflictPolicy.APPEND_MERGE`）形成纵深防御，确保任何并发写入都不会静默丢失历史。

---

## 演进补充 · 2026-12-31（方案 C：服务器只读感知 + 离线隔离 Python 沙箱）

### 为什么需要这一层？
上线后真人实测发现两个边界：
1. `FeishuTools` 将文件读写严格锁在 `.feishu-agent-workspace`，小飞看不到宿主机资源、服务状态和 `/var/lib/quant-history15` 本地仓库已有数据（如 `sh513100.parquet`、`sz159941.parquet`、`fund/513100.parquet` 等）；
2. `quant_backtest` 面向策略面板固定了 4 只 ETF × 4 种模板，面对自定义双因子策略（例如回调 + QDII 溢价率）无法现场验证。

### 权限分离设计（不给飞书主进程放权）
- **只读探查套接字**（`deploy/quant-inspect.socket` + `deploy/quant-inspect@.service` + `deploy/scripts/quant_inspect.py`）：
  - `SocketUser=quant-feishu`、`SocketMode=0600`、`DynamicUser=yes`、`PrivateNetwork=yes`、`BindReadOnlyPaths=/var/lib/quant-history15:/data/quant-history15`；
  - 仅接受确定性 JSON 操作 `{"op":"status"}`（白名单服务 + CPU/RAM/Disk）与 `{"op":"catalog","query":"..."}`（`history15.json` 总览 + Parquet 元数据/列名/起止日期检索），**无任意代码执行、无密钥**。
- **离线隔离 Python 沙箱套接字**（`deploy/quant-sandbox.socket` + `deploy/quant-sandbox@.service` + `deploy/scripts/quant_sandbox.py`）：
  - 每次执行由 systemd 按需派生全新临时实例：`DynamicUser=yes`、`PrivateNetwork=yes`、`ProtectSystem=strict`、`ProtectHome=yes`、`PrivateTmp=yes`、`CapabilityBoundingSet=`、`SystemCallFilter`、`InaccessiblePaths` 屏蔽全部密钥目录与宿主机套接字、`MemoryMax=512M`、`CPUQuota=150%`、`TasksMax=32`、`RuntimeMaxSec=100`；
  - 仅只读挂载 `/data/quant-history15`，预装 `/opt/quantlab/research-v1/.venv`（`numpy`/`pandas`/`pyarrow`/`duckdb`），Python 子进程再叠加 `-I -B`、`RLIMIT_CPU`、`RLIMIT_FSIZE=16MiB`、`RLIMIT_NOFILE=128`。
- **Java 21 接入层**：
  - `UnixJsonClient`（原生 `UnixDomainSocketAddress` + 1 MiB 响应体上限）与 `ServerSandboxTools`（`sealed interface SandboxOutcome` + 模式匹配 `switch`），新增 `server_status`、`quant_data_catalog`、`quant_python_sandbox` 三个只读工具，仅在 `AgentFactory` 的 `CHAT` 入口注册（`SCHEDULED` 入口结构级隐藏）。

### 验证边界（诚实口径）
- **已验证**：`python3 -m py_compile` 语法检查通过；`mvn -o clean verify` **25/25 通过**（含 `ServerSandboxToolsTest` 真实 Unix Domain Socket 往返、超时钳制、超长拦截以及 `AgentLifecycleAcceptanceTest` A4 入口工具可见性断言）。
- **待云端部署验证**：在 `tenchCloud` 运行 `deploy/deploy-tenchcloud.sh tenchCloud` 启用 `quant-inspect.socket` / `quant-sandbox.socket` 后，实测只读挂载、无网隔离与 `513100`/`159941` 真数据回测脚本。

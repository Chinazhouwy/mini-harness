# MiniHarness 会话交接（2026-11-21）

> 本文件由旧会话收尾时生成，用于「新起一个会话」后直接接续。旧会话内容过长，已压缩为多段摘要；本文件是面向新会话的可读入口。
> 工作区：`/Users/chinazhouwy/doc/MiniHarness`　分支：`codex/miniharness-self-evolving-v01`
> HEAD：`4e3b94a 完善飞书动态驾驶舱与调用详情监控`（已 push，与 origin 同步）

## 0. 新会话开场可直接复制这段话

```
继续 /Users/chinazhouwy/doc/MiniHarness 的飞书 Bot 项目。先读 docs/SESSION-HANDOFF-2026-11-21.md 了解全部状态。
当前两个开放任务：
1）BotManager + 定时任务运行时自我创建/停止（我还没确认方案里的两点，请先问我确认再动手）；
2）补主 Bot 与子 Agent 的 AGENTS.md / MEMORY.md / SOUL.md / USER.md 分层文件（之前已说「都补一下」）。
另外：新方案动手前先对照现有开源 Agent/Bot 的良好设计（AgentScope Harness、dsh-bot、Pi、Grok Bot），把对照结论写进方案再实现。
规则：中文回答；不提交/不 push（除非我明说）；不启动服务；不打印或提交本地密钥；探索性方案先分析再改代码。
```

## 1. 硬规则（用户多次强调，必须遵守）

- **中文回答**。用户 m03725 明确要求过。
- **只有用户明说「提交」才 git commit，明说「push/提交推送」才 push**。提交说明用中文。反例：m02056 因助手擅自提交 a447591 被纠正，已 reset。
- **不主动启动服务**。服务一直由用户在 IntelliJ 里自己跑 `FeishuBotApplication.main`，改完代码只提醒用户重新构建并重启。
- **不打印、不提交、不写入任何密钥**。本地配置 `config/feishu.local.properties`（App ID/Secret）与 `config/openrouter.local.properties`（模型 apiKey/baseUrl）已在 .gitignore 忽略；提交前用本地敏感值对 diff 做扫描是惯例。
- **探索性/方案性问题先给可行性与取舍分析、等用户确认再改代码**。来源 m03338「别着急改，下次，先和我聊聊分析下可行性再说」，已写入 `/Users/chinazhouwy/.codex/memories_v2/extensions/ad_hoc/notes/2026-11-20-discuss-before-changing.md`。直接的实现指令（「试试呗」「补一个吧」）才可直接落码。
- **设计前先对齐开源良好实践（m05222 用户新增要求，原话「这个很重要」）**：BotManager / 分层记忆 / 定时任务在动手前，先对照现有开源 Agent 与 Bot 的设计，吸收其思路，不要把当前 demo 的临时写法固化成架构。至少覆盖：AgentScope Harness 的 workspace/memory/subagent 隔离与 overlay 机制、dsh-bot 的 bot.json + MEMORY/SOUL/USER 分层与任务队列、Pi 的最小工具集与扩展层、Grok Bot 的常驻具名 Bot 与独立会话。对照结论要写进方案再落码；明确写出哪些照抄、哪些裁剪、为什么。
- **Demo 偏好**：简单直接、少量核心类、清晰日志、中文注释；不要一堆断言；每次「下一个」推进一个小专题。
- 服务由用户启动，日志统一在项目根 `logs/`。

## 2. 环境与构建

- Java 21；Spring Boot 4.1.0；AgentScope `2.1.0-SNAPSHOT`（根 pom 属性 `agentscope.version`）；飞书 `com.larksuite.oapi:oapi-sdk:2.8.5`。
- Maven 可执行文件：`/Users/chinazhouwy/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn`
- 常用验证：`mvn -f app/feishu/pom.xml clean test`（当前 **11 个测试全绿**）。从仓库根 `mvn -pl app/feishu -am test` 也可用（早期失效 module 已从根 pom 移除）。
- 启动命令见 `app/feishu/README.md`：先 `mvn -f miniharness-core/pom.xml -DskipTests install`，再 `mvn -f app/feishu/pom.xml clean package -DskipTests`，`java -jar app/feishu/target/app-feishu-0.1.0.jar`。
- origin：`https://github.com/Chinazhouwy/mini-harness.git`。
- `.gitignore` 关键项：`**/openrouter.local.properties`、`**/feishu.local.properties`、`logs/`、`.feishu-agent-workspace/`、`/.archify/`。
- AgentScope 源码已解到 `/tmp/agentscope-core-src`、`/tmp/agentscope-harness-src`；dsh-bot 参考 clone 在 `/tmp/dsh-bot-ref`。这些是临时目录，新会话若不存在需重新解包（jar 在 `~/.m2/repository/io/agentscope/...`）。

## 3. 项目全貌

主线是 `app/feishu`：一个 Spring Boot 常驻飞书机器人，长连接收消息 → AgentScope core `ReActAgent` 推理 → 回发飞书，配套深色终端驾驶舱监控页。

其余模块是**学习实验与历史资产，当前不动**：

- `study/study-spring-ai`、`study/study-spring-ai-alibaba`、`study/study-agentscope`：8 组核心实验（MCP、压缩、长期记忆、RAG、Skills、权限、检查点、工作流/子 Agent、三框架同题比较）全部完成，文档 `docs/THREE-FRAMEWORK-COMPARISON.md`。
- `miniharness-core`：只保留 `ModelConfig`（读本地 properties 建模型），被 app/feishu 依赖。
- `miniharness-runtime` / `studio`：早期 v0.1 自进化闭环原型（`docs/DESIGN-v0.1.md`、`TECH-REPORT-v0.1.md`、`STUDIO-GUIDE.md`），用户已明确「Studio 完全不是想要的」。
- **已删除并有备份**：`app/bot-team` + `miniharness-plugin`（备份 `/Users/chinazhouwy/doc/miniharness-bot-team-backup-20261120.tar.gz`）、`app/task-assistant`（备份 `/Users/chinazhouwy/doc/miniharness-task-assistant-backup-20261120.tar.gz`）。根 pom 里对应的失效 `<module>` 行已删，否则 Maven 报 `Child module .../pom.xml does not exist`。
- `.archify/` 是架构图/截图产物（未跟踪、已忽略），不要动、不要提交。

## 4. app/feishu 当前文件清单（main Java + 6 个测试 + 2 个资源）

主代码 `app/feishu/src/main/java/com/chinazhouwy/miniharness/feishu/`：

| 文件 | 作用 |
| --- | --- |
| `FeishuBotApplication.java` | Spring Boot 入口；main 里用 `ProjectPaths.home()` 覆盖 `logging.file.name` |
| `ProjectPaths.java` | 从 class/jar 位置向上找 `.git` 定位项目根，可用 `-Dminiharness.home` 覆盖；解决「从任意目录启动日志散落」 |
| `FeishuConfig.java` / `AppCredentials.java` / `FeishuMessageCodec.java` / `FeishuSender.java` | 飞书 SDK Bean、凭证加载（env → `-Dfeishu.config` → 默认向上找 `config/feishu.local.properties`，日志只显示 appId 前 6 位）、解析 `content.text`、发消息 |
| `FeishuBotListener.java` | `EventDispatcher` + `com.lark.oapi.ws.Client` 长连接；虚拟线程池收消息；用 `aiReplyService.newContext(chatId, messageId)` 生成统一 traceId，写 MESSAGE_RECEIVED / MESSAGE_SENT 事件 |
| `AiReplyService.java` | `agent.streamEvents(userText, context)` 取结果；sessionId = `bot.id() + ":" + chatId`；回复前加 `【小飞】`；写 AGENT_REPLY 事件 |
| `AgentFactory.java` | 每次新建 `ReActAgent`，挂 7 个工具、`JsonFileAgentStateStore(logs/feishu-agent-state)`、`ModelRequestLogMiddleware`、`eventStore.middleware()` |
| `AiConfig.java` | 用 `ModelConfig.loadProperties()` 建 `OpenAIChatModel`，注入 `AgentFactory` |
| `Bot.java` / `BotRegistry.java` | `record Bot(String id, String name, String persona)`；当前只有一个写死 `MAIN = 小飞`，`defaultBot()` 返回它 |
| `FeishuTools.java` | Pi 风格四工具 `read/write/edit/bash`（复用 AgentScope Harness `FilesystemTool` + Core `ShellCommandTool`，SANDBOXED 到 `.feishu-agent-workspace/`）；bash 放开命令白名单但拦命令串联与 `./..` 越界；`write()` 额外写独立记录 `logs/feishu-write-record.log`（sessionId+path+fileUrl+result）；`spawnAgent(model, stateStore, webTools, eventStore)` 用官方 `SubAgentTool/SubAgentProvider/SubAgentConfig` 造 `spawn_agent`，子 Agent 只挂四工具 + 联网工具、不递归 spawn |
| `DeepSeekWebTools.java` | `web_search` / `web_fetch`，调 DeepSeek 官方 `/v1/tools/search`、`/v1/tools/fetch`（Bearer 来自 ModelConfig），结果截断，不打印 key |
| `ModelRequestLogMiddleware.java` | `ON_MODEL_CALL` 打印完整真实请求（逐条 Msg JSON），带全局请求编号 |
| `AgentEventStore.java` | 事件底座：JSONL 按天落盘 + 进程内 Reactor `Sinks.Many` 总线；`newContext` 生成 traceId；`middleware()` 在 `ON_MODEL_CALL`/`ON_ACTING` 聚合出 `MODEL_CALL_DETAIL`/`TOOL_CALL_DETAIL`（modelId、入参、出参、耗时，裁剪 4000 字符单行化）；`byTraceId/bySessionId/recent/stream` |
| `MonitorController.java` | `GET /api/events`(traceId/sessionId/limit) 与 `GET /api/stream`(SSE) |
| `SchedTask.java` | **用户刚放的空壳，见第 7 节** |

资源：`application.properties`（logging 等）、`static/monitor.html`（约 290 行单页，深色 Grok Bot Terminal 风格驾驶舱：窗口标题栏、圆形暂停、metrics、7 个 ROLES 卡片、中央 LIVE FLOW 蛇形布局执行球、EVENT LOG、TRACE HISTORY；点卡片/节点/日志开详情浮窗，显示模型与工具的入参/出参/耗时；SSE 实时、JSONL 回放历史）。

测试：`AppCredentialsTest`、`FeishuMessageCodecTest`、`FeishuBeanCreationTest`、`DeepSeekWebToolsTest`、`FeishuToolsTest`、`AgentEventStoreTest`，共 11 例，全部离线不连真实模型/飞书。

日志（`logs/`，已忽略）：`feishu-bot.log`、`feishu-events-YYYY-MM-DD.jsonl`、`feishu-write-record.log`、`feishu-agent-state/feishu-user/<base64 session>/agent_state.json`。`agent_state.json` 是会话历史，不是长期记忆文档。

## 5. 提交脉络（近 → 远，全部中文说明）

`4e3b94a` 完善飞书动态驾驶舱与调用详情监控（已 push）→ `0a0c5ce` 新增飞书事件观测与动态执行球监控 → `dca11cb` 放开飞书工具命令限制并让子Agent联网 → `53a4f00` 增加 DeepSeek 联网工具 → `d7e7af8` 补充真实模型请求日志 → `350379f` 飞书 Bot 建档并清理未用模块（已 push）→ `19a8c0a` Pi 风格四工具 → `7114196` 简化会话持久化为 JsonFileAgentStateStore → `ad0b9f2` / `979285e` 早期持久化与 Spring Boot 化 → `fef6f24` 目录重组 → 再往前是 26feb4f 三框架比较、学习实验 8 组、runtime/studio v0.1 系列。

## 6. 关键概念结论（最近几轮问答，避免重复调研）

- **当前跑的是 `io.agentscope.core.ReActAgent`，不是 `HarnessAgent`**。app/feishu 用到 `io.agentscope.harness` 只有 `LocalFilesystem` / `FilesystemTool` / `LocalFsMode` 三处（只为拿文件工具）。所以 Harness 那套 memory/workspace/子 Agent 隔离机制目前一行都没启用。
- 现状 = 硬编码 persona（BotRegistry）+ 按 `botId:chatId` 持久化的 `agent_state.json` 对话历史 + 事件 JSONL。没有 `MEMORY.md` / `AGENTS.md` / `SOUL.md` / `USER.md` / `agent.md` 参与运行。
- **文件名出处要分清**（m05151 已答复）：
  - AgentScope Harness 官方常量（`WorkspaceConstants.java:23-36`）：`AGENTS.md`（人设+项目约定，全文注入，上限 100KB）、`MEMORY.md`（curated 长期记忆，只能用 `memory_save` 更新）、`memory/YYYY-MM-DD.md`（追加账本）、`KNOWLEDGE.md`、`skills/<n>/SKILL.md`、`subagents/<id>.md`、`PLAN.md`、`tools.json`。`SOUL.md/USER.md/MEMORY-CORE.md/agent.md/小写 memory.md` 在 Harness 源码里零命中。
  - `SOUL.md/USER.md/MEMORY-CORE.md` 是 **dsh-bot** 的另一套：四个根文件 `MEMORY.md/SOUL.md/USER.md/MEMORY-CORE.md` 全文进上下文，`notes/` 只贡献 name+description，「移动文件即升降级」，凭据硬门拒写；`bot_memory` 的 kind 决定落点。
  - `/Users/chinazhouwy/.dsh/AGENTS.md` 是 DSH 协作环境全局指令，与飞书 Bot 记忆无关。
- **Harness 里有多少文件**（m05151 已答复）：jar 里没有这些 md 模板，都是运行时应用创建的。`agentscope-harness-2.1.0-SNAPSHOT.jar` = 497 条目（445 class + 47 目录 + 5 资源）；sources 解出 300 文件 = 295 java + 5 非 java。按 class 分包：skill 65 / sandbox 61 / filesystem 44 / gateway 43 / subagent 37 / middleware 34 / tool 33 / context 26 / memory 25 / team 18 / session 11 / tools 10 / workspace 9 / verification 6 / bus 6 / coordination 3 / artifact 3 / observation 2。
- **子 Agent 的 MEMORY.md**（m05147 附问，已答复）：Harness 里 ISOLATED 且未指定 workspacePath 时自动建 `mainWorkspace/agents/<name>/workspace/`，可有自己 AGENTS.md/MEMORY.md；SHARED 时根恒为主工作区，子定义的 skills/knowledge/MEMORY.md 被显式忽略；`RemoteFilesystemSpec.java:267-277` 按 effectiveAgentId 做 exactFileOverlay，每个 Agent 各看各的一份。当前飞书项目里子 Agent 是 core `SubAgentTool` 手工拼的，session_id 每次 UUID，与主 Agent 共用一个 state store，没有任何 per-Bot/per-subagent 记忆文件。
- **父子 Agent 信息交互**（m05065 已答复）：实时委派走当前 JVM 内存（Reactor/工具调用），无专门父子消息队列文件；三层落盘 = 主 `agent_state.json` + 子 `agent_state.json` + `feishu-events-*.jsonl`（含 `SUBAGENT_EVENT` 带 parentSessionId）。SSE 总线重启即失，JSONL 可回放。
- **`feishu-write-record.log` 没生成的原因**（m05094 已答复）：只记录模型显式调用 `@Tool(name="write")`；那次测试模型只用了 spawn_agent/web_*/bash，Java 直接落盘的 agent_state.json / JSONL / feishu-bot.log 都不经过 `FeishuTools.write()`。
- **AgentScope 中间文件不自动清理**：`FilesystemTool`/`ShellCommandTool` 无清理语义，文件归应用管；框架内的 temp 只清它自己原子写/skill 目录。

## 7. 当前工作区精确状态（写本文件时）

`git status --short` 在写本文件**之前**只有一行：

```
AM app/feishu/src/main/java/com/chinazhouwy/miniharness/feishu/SchedTask.java
```

即：暂存区是 4 行空类（`package ...; public class SchedTask {}`），工作区又在上面加了 `@Scheduled` 空 `test()` 方法。**这个文件目前不会运行**：没有 `@EnableScheduling`、类上没有 `@Component` 不被扫描、`@Scheduled` 没给 cron/fixedRate。它是用户为「定时任务」放的起点，助手两轮都声明「这轮没动它、没提交」。

本交接文档生成后，git status 会多一行未跟踪的 `?? docs/SESSION-HANDOFF-2026-11-21.md`（未提交，符合规则；若新会话要提交需用户明说）。

`logs/` 下现有：`feishu-bot.log`(178K)、`feishu-events-2026-11-21.jsonl`(2.1M)、`feishu-write-record.log`(221B)、`feishu-agent-state/`。用户 IntelliJ 曾起过 PID 43730；当前是否存活未核（助手不主动查进程/启服务）。

## 8. 最近对话链与开放任务（新会话从这里接）

按时间：

1. m05132 取消「部署到服务器」（remote profile `tenchCloud` 存在，但从未连接、未部署）。
2. m05135「主要现在不是 harness, 是 react 所以很多细节都没有是吧」→ 已答复：是 core ReActAgent，Harness 细节都在 study 实验里；两条路 = 换 HarnessAgent（重写成本高、默认预装一堆工具，与「只留四工具」相反）或继续 ReAct 补薄薄 MEMORY.md。用户选了后者。
3. **m05147「补一个吧，都补一下，对了子agent 的MEMORY.md 是怎样的？」→ 已授权但【未实现】**。助手随后被概念追问打断，m05153 声明「这轮只做只读盘点，不改代码」。
4. m05151 文件名作用 + Harness 文件数量 → 已答复（见第 6 节）。
5. m05181「我感觉我现在需要一个所谓的 botmanager 了，这样我的定时任务可以挂到对应的bot上而不乱」→ 助手给了方案对比：A 注解式 / **B 配置式动态注册（推荐）** / C dsh-bot 任务队列；结论 BotManager 管三件事（花名册、任务归属、执行入口），并指出四个「不乱」要点（任务无来源消息需显式 targetChatId、session 空间必须 `botId:task:<taskId>` 隔离、同 Bot 串行加锁、defaultBot 改 @ 路由）。**未动代码**。
6. **m05193「定时任务还得实现自我创建和停止」→ 助手给出修订方案，最后一轮方案【尚未被用户确认】**：运行时动态任务表取代静态 @Scheduled；`BotTask(taskId/botId/cron/prompt/targetChatId/createdBy/createdAt/enabled)` + `BotManager` 持 `Map<String, ScheduledFuture<?>>`，`createTask/cancelTask/listTasks` 用 `ThreadPoolTaskScheduler.schedule(Runnable, CronTrigger)`，`cancel(false)` 只取消未来触发；cron 显式 `Asia/Shanghai`；任务定义落盘 `logs/bot-tasks.json`（含真实 chatId，别提交），启动 reload 恢复；**防循环依赖**（若 FeishuTools 注入 BotManager 会形成 `BotManager → AiReplyService → AgentFactory → FeishuTools → BotManager` 环，需抽 `BotTaskExecutor` + ObjectProvider 或 Spring 事件）；模型自助层单独 `BotTaskTools`（`schedule_task/cancel_task/list_tasks`），护栏 = cron 校验 + 每 Bot 上限 20 + targetChatId 必填 + `feishu.task.self-manage` 默认关；create/cancel 写事件便于监控。落地四步：① BotTask + 落盘 + BotManager 动态生灭 + HTTP 接口 ② BotTaskTools 与开关 ③ 触发链路接 AgentFactory/FeishuSender ④ 事件/监控页/测试/README。
   助手最后一句是「**你确认两点我就从①开始写**：一是『自我创建』按模型调工具来落地（而不是只做系统内部动态注册），二是任务定义落盘、重启自动恢复」。
7. m05197 要求「把当前会话的整体内容都总计，新起一个会话吧」。
8. **m05222「我觉得新对话里要考虑一点，就是现在我们的设计要充分考虑到现有的开源的 agent 和 bot 的良好设计思路，这个很重要」** → 已写入第 1 节硬规则与第 9 节第一步，作为新会话的设计前置约束。

### 开放任务清单

- **【最高优先，等确认】** BotManager + 定时任务运行时自我创建/停止。上一轮助手明确要求用户确认两点后才动手；新会话**先复述这两点请用户确认，不要直接写码**（触发 m03338 规则 + 助手自己的承诺）。
- **【已授权，未实现】** m05147：补齐主 Bot 与子 Agent 的 `AGENTS.md / MEMORY.md / SOUL.md / USER.md` 分层文件，薄层读进 system prompt + 回复后按规则追加关键事实；不换 HarnessAgent、不加新依赖。注意这与 BotManager 有依赖：分层文件的目录结构最好按 `bots/<botId>/` 组织，和 BotManager 的花名册一起设计，避免做两遍。
- **【设计约束，m05222】** 上述两项实现前，先补一轮开源设计对照（清单见第 1 节），输出简短结论：哪些照抄、哪些裁剪、为什么。用户明确说「这个很重要」。可复用本会话已有的调研结论（第 6 节 + `/tmp/dsh-bot-ref` + Pi/Grok Bot 对标），但新会话应重新确认源码版本与链接，不要凭记忆当事实。
- 【已取消】部署到 tenchCloud 服务器。

## 9. 建议的新会话第一步

读本文件 → 用 `git status --short` / `git log --oneline -3` 核实状态没漂移 → **先做一轮开源设计对照（m05222，新增）** → 向用户确认第 8 节那两点（自我创建的含义、是否落盘恢复）→ 再决定先做 BotManager 还是先做分层文件（建议合并设计：`BotManager` 的花名册直接指向 `bots/<botId>/` 下的 AGENTS.md/MEMORY.md）。改代码前保持「先分析后动手」，改完跑 `mvn -f app/feishu/pom.xml clean test`（基线 11 绿）与 `git diff --check`，并做敏感值扫描。

## 10. 常见坑速查

- Spring Bean 上 `@Bean(destroyMethod="close")` 但 `com.lark.oapi.Client` 没有 close() → `BeanDefinitionValidationException`。已改 `destroyMethod=""`。
- `@ConditionalOnMissingBean(FeishuBotListener.class)` 放在 Listener 自己身上会让组件扫描把自己排除，启动后直接退出。Listener 是普通 `@Component`。
- 根 pom 引用不存在模块的 pom 会让所有 `-am` 构建失败，报 `Child module .../pom.xml does not exist`。
- 自定义 `AgentTool` 手写反射 / `ToolSchemaGenerator.generateSchema` 都编译不过（包私有）；用公开的 `@Tool` 注解 + `Toolkit.registerTool` 或官方 `SubAgentTool`。
- `streamEvents` 的 `doOnNext` 需要 lambda 绑定 context，方法引用 `eventStore::agentEvent` 参数不匹配。
- AgentEventStore 测试里 `context.get(...)` 返回 Object，别走之前那条强转路径（曾出现 String 无法转 char 数组的报错）。
- 断言 `durationMs` 从 JSON 反序列化可能是 Integer，用 `((Number) v).longValue()`。
- 前端内联 JS 用 Electron runtime node `--check`，必须带 `ELECTRON_RUN_AS_NODE=1`。
- 用户 IntelliJ 里跑的是已编译的旧 class，改完 Java 必须让用户重新 Build + 重启才生效；静态 HTML 改完刷新即可（若被 Spring 静态资源缓存则重启）。
- 写长 Markdown 别用 run_code 的 TS 模板字符串（Markdown 里的反引号会提前结束字符串、个别转义会报解析错）；用 quoted heredoc 或字符串数组 join；顶层变量用块作用域包起来，别复用已声明的 const 名。

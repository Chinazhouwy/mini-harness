# 主应用架构与设计取舍

## 2027-01-02 R-015 研究审核与因子笔记

审核通过的沙箱脚本默认和上限为 85 秒，普通脚本 25/35 秒，systemd 上限 100 秒。各次调用不共享临时目录。研究笔记保存成功后清除待保存标记，禁止同一成功结果重复保存。发送新设计前如尚有未保存检验，先提示保存，仅数据探查允许明确跳过。

聊天工具 quant_review 经既有隔离 socket 的 review 请求送 Neon XHigh，Neon XHigh 55 秒，明确可重试的通道失败由 Helium High 以同一审稿指令再审 40 秒，REVISE 不切换。按 RuntimeContext 存储本轮审核，重审撤销前一结果。EXPLORE、FOLLOWUP 和明确要求审核时，沙箱及研究保存校验 ACCEPT。只校验本轮审核状态，不能证明代码逐行符合方案。quant_save_note 仅取同轮同次审核下最近成功的脚本，手填描述和日期由服务校验格式。research_note 只作草稿，不参与交易和收益计分。

## 2027-01-02 R-014 长对话执行时限

AgentScope 2.1.0-beta2 的 ReActAgent.Builder 默认 maxIters=10，要求正整数。AgentFactory 仅给 CHAT 设 Integer.MAX_VALUE，实际由 AiReplyService 的 timeout 和 blockLast 限时。每轮仍执行原中间件，调用次数增加会增加用量。不会自动重放已中止的历史任务。

## 2027-01-02 R-013 Gemini 通道诊断

GeminiIntent 校验响应模型和分类。FeishuBotListener 直接处理通道自检，聊天路径用 RuntimeContext 传递分类结果，WorkspacePromptMiddleware 在本轮提供真实路由说明。quant_inspect 只读清单加入两个 socket。

## 2027-01-02 R-013 云端 Gemini 意图识别

FeishuBotListener 鉴权并优先处理控制命令，GeminiIntent 调用原 quant-gemini.sock 的 intent 分支。只接受固定分类标签。STATUS 查本人进度，BACKTEST 经代码及否定语检查后进入 StudyJobService。EXPLORE 和 FOLLOWUP 带任务提示交给原聊天助手，CHAT 保留普通问答。提示不改变聊天工具权限。自然语言分类发生在普通消息去重后，尚未入队时崩溃不保证恢复。

## 2027-01-02 R-012 云端 Gemini 研究规划

quant-study → 私有 Unix 套接字 → quant-gemini@.service → agy-cloud。按请求启动，独立系统用户。研究服务验证计划、编译受限表达式后沿用原沙箱和保存服务。见 [任务模型](TASK_MODELS.md)。

## 2027-01-02 R-011 飞书异步研究

FeishuBotListener 在普通消息去重前区分直接研究。StudyJobStore 以消息唯一键登记 SQLite。StudyJobService 单消费者，提交唤醒并每分钟扫描。执行租约 120 秒并续租，发送租约 45 秒，按租约代次隔离旧写入。研究最多 3 次，结果先落库再用稳定 UUID 最多发送 5 次。跨飞书去重窗口不能保证只送一次。quant_study.py 在 /var/lib/quant-study-jobs/jobs 加锁并原子保存计划和每组结果，核验输入及数据版本，按固定 request_id 请求原有保存服务。数据变更需重新发起。

## R-005 主备路由

[配置、切换与验收](TASK_MODELS.md)。飞书接收运行于腾讯云，量化由 quant-idea 和 quant-study 分别执行。下面的 R-004 为历史设计。

## R-004 量化入口

**12 月 30 日 16:45 更新**　飞书本人私聊以“回测”开头即可按需发起单次研究。可在[原工作台 · 策略管理](http://127.0.0.1:8766/#research)刷新查看。Mac 上的飞书入口需在线。云端 MiniHarness 量化入口复用 my-quant 的 OpenCode Go（deepseek-v4.1-flash-fast）。原定时任务保持原状，单次研究不会订阅交易提醒或下单。

只部署 app/feishubot 中的 QuantResearch 按需入口。ModelConfig.quantResearch() 验证 Go 提供方、地址、模型及密钥。模型仅生成结构化参数，固定的 Python 工具执行白名单规则。独立开发环境和其他工具的模型配置保持原样。

[项目目标](../README.md) · [需求](REQUIREMENTS.md) · [进度](PROGRESS.md)

## 代码现状

[根 POM](../pom.xml) 默认只构建 [app/feishubot](../app/feishubot)。目标 Java 21，Spring Boot 4.1.0，应用指定 AgentScope Java 2.1.0-beta2。父工程的 AgentScope 快照版本供旧学习模块使用。下图是源码调用关系，运行验证见进度表。

```text
FeishuBotApplication (Java 21 虚拟线程 + Spring Boot 4.1 + AppCDS)
  ├─ SqliteDatabase (WAL + 1写锁 + 4只读池 + BEGIN IMMEDIATE)
  │    ├─ SqliteAgentStateStore (乐观锁 CAS + 旧 JSON Base64URL 无损迁移)
  │    ├─ AgentEventStore (异步批量落盘 + 跳过高频 Delta + 14天自动裁剪)
  │    ├─ FeishuMessageDedupStore (message_id 幂等去重 + 7天裁剪)
  │    ├─ ScheduledTaskStore / BotTaskScheduler (SQLite 持久化 + 旧 JSON 导入)
  │    └─ MemoryEvolution (SQLite 队列 → 提炼四份 Markdown 画像)
  ├─ AiConfig → OpenAIChatModel (兼容 DeepSeek / OpenCode Go) + 复用 AgentFactory
  │    ├─ CHAT Agent (15 工具：文件沙箱 / 联网 / spawn_agent / schedule+stop+list_tasks / quant_backtest+quant_strategies / server_status+quant_data_catalog+quant_python_sandbox / list_tools)
  │    ├─ SCHEDULED Agent (7 工具：结构隔离，不暴露定时管理、量化研究与服务器沙箱工具)
  │    └─ Middleware 链：WorkspacePromptMiddleware → ToolResultEviction → Compaction → RepeatedFailureGuard → 脱敏日志 → 监控
  └─ FeishuBotListener (systemd 加密凭据校验 + 白名单 + 去重 + text/post 富文本 + 虚拟线程)
       └─ AiReplyService → SessionTurnCoordinator(LocalSessionTurnGate) → FeishuSender(Card 2.0) → Phaser 在途排空优雅停机
```

完整分步演进、AgentScope 2.1 机制拆解与本机/云端实测数据见 [HARNESS_REFACTOR_PLAYBOOK.md](HARNESS_REFACTOR_PLAYBOOK.md)。

| 保留范围 | 现有职责 | 当前边界 |
|---|---|---|
| messaging、config、启动类与 ProjectPaths | 长连接、消息解析、发送、凭证与路径定位 | 实际启动会访问飞书。未证明消息重投安全 |
| bot | BotRegistry 只有小飞。AiConfig 装配模型和工厂，AiReplyService 管理单次调用 | 工厂在容器里复用，每次 run 新建并关闭 Agent。未保证两个不同 Agent 的会话写入顺序 |
| AgentWorkspace、MemoryEvolution、bots/main | 合并角色与会话资料，私聊空闲后整理 Markdown | JSON 会话历史与长期资料分开。未验证超长对话压缩质量、自动纠偏或中断续跑 |
| tool | 读写与编辑、联网、子 Agent 委派、工具列表 | 现有文件工具仍需核对授权边界，未建立企业文件服务 |
| schedule | 聊天注册或停止任务，JSON 保存定义，单进程重建 Cron 计时器 | 无分布式抢占、遗漏补跑或外部投递去重保证 |
| （已迁出）mq / pricesync / task / delivery | 分布式可靠消息、调价同步、DB 任务调度与外部渠道幂等投递练习 | 已迁移至 `advancedJava/jdk17`（`com.advancedjava.distributed.*`），主应用不再引入 MySQL / MyBatis-Plus / RocketMQ |
| monitor、static/monitor.html | trace、历史查询、SSE 和监控页 | 事件可用于排查，无法凭日志判定远端操作是否生效 |

[逐类导航](../app/feishubot/README.md)列出代码入口。聊天使用 botId:chatId，定时执行使用 botId:task:taskId，后者按目标 chatId 读取提示资料。仅聊天入口传入绑定 botId、chatId 的 ScheduleTaskTool。保持这三个边界是重构的前提。

## R-001 设计输入，尚未决策

[AgentFactory.create](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AgentFactory.java) 在创建时固化提示词和工具。[AiReplyService.run](../app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AiReplyService.java) 在调用结束时关闭实例。把这个工厂的结果直接放进全局变量会沿用第一次的会话资料和工具绑定，并留下关闭时机问题。双重检查锁只涉及初始化。

| 候选 | 能复用什么 | 需要证明什么 |
|---|---|---|
| 每轮创建，沿用当前方案 | 模型、工厂、状态存储 | 同会话跨实例如何协调读写，调用结束的清理成本 |
| 按 Bot 和执行入口复用 | Agent 与稳定工具，聊天和定时保留不同工具集 | 提示词与工具参数按本轮可信上下文解析，容器退出时才关闭共享资源，状态键兼容 |
| 按会话持有 | 会话级 Agent | 活跃会话数、淘汰与在途请求的冲突、资料更新方式。需求明确前不引入缓存 |

**源码记录**　核对本机 agentscope-core-2.1.0-beta2-sources.jar。ReActAgent.threadKey、callSerializationKey 定位会话键。AgentBase.serializeOnKey 借助实例字段 callGates 协调同键调用，两个独立实例不共享这张表。ReActAgent.seedSystemMsg 调用 applySystemPromptMiddlewares，可继续研究每轮提示词注入。close 的归属随实例生命周期变化。以上是源码观察，尚未得到并发运行结果。

## 后续依赖方向

飞书适配层负责接收和投递。聊天与定时入口调用应用服务，服务协调 Agent、工作区和任务。工具只调用获授权的业务操作。若引入持久化执行器，由它处理状态、租约和重试，避免让底层调度依赖飞书 SDK 或模型提示词。只有出现真实复用需求时才提取 SDK。

[网页参考助手](../study/reference/README.md) 可单独打包，单向复用主应用的 ModelConfig 与 DeepSeekWebTools 两个源文件。它的 H2、MyBatis、审批和后台工作队列不能计入主应用。[历史 Studio](../study/studio/README.md) 面向已移除的 task-assistant，当前监控页不依赖它。其余 study 模块按原样保留。

## R-002 数据库调度

`TaskEngine.poll` 依次生成计划任务、批量领取到期任务、预留未来任务。计划行加锁后，在同一事务内插入任务并推进下次时间。预留复用 `WAITING` 的执行机和租约字段，本地只保存最近一次唤醒时间。领取 SQL 确认到期后才递增任期与执行次数，设置执行截止时间。业务调用在领取事务提交后执行。原有飞书 JSON 定时器独立运行。

## R-006 飞书回复模型标识

ReplyModelMiddleware 在推理完成时读取当轮路由和切换记录。直接研究由 quant_study 返回模型。发送时才附加标签，卡片用原生 hr，记忆保留原文。

聊天运行时观察 AgentScope ExceedMaxItersEvent，当轮以 LIMIT 记录 AGENT_REPLY。此事件触发总结，服务不退出，不能用服务重启替代续跑。

## R-007
FeishuBotListener 验证绑定私聊和本人后在模型调用前处理 PortfolioLedger。独立 data/portfolio.db 保存 daily_positions 和 daily_operations。latest_positions 逐平台选择最近一次完整快照。deploy/scripts/portfolio_import.py 通过 stdin 接收经本地核对的完整平台日批次，单位为分。同批可重复导入，同日冲突拒绝。批内户别不跨日关联。发布前备份数据库，发布不替换业务数据。

## R-008
portfolio-marks.timer 北京时间 08:15、22:15 重估。外部行情接口仅查询公开代码。daily_marks 按估算日、平台、户别、代码、份额类别保存，写入前复查底表，保留行情日和持仓日。本人私聊「分析我的持仓」「分析持仓 支付宝」走隔离的聊天模型，不给工具、记忆、原始问题或原始仓位，先算匿名风险分档，返回时再拼接私有事实。查「最新估值」「每日估值 YYYY-MM-DD」不调用模型。

R-009 FeishuSender 按 message_id 申请 Typing，按返回的 reaction_id 撤回。监听器使用 try-with-resources 覆盖排队与处理，表情接口失败仅记录告警。

R-010 在过滤出最终结果之前用 Reactor timeout 观察原始 Agent 事件，聊天另有总时限；沿用原订阅、会话锁和 Typing。备用首包未到时才可重试一次。

# 进度与验收记录

## 2027-01-02 R-015 研究审核与因子笔记

云端隔离消息回放中，备用 Helium High 退回后再接受了修改的设计，DeepSeek 自动修复索引、超时和只读数组问题后跑出诊断结果。发现更换假设前可能漏存前一反证，已添加未保存检查及重复保存测试。

本地 Java clean verify -DlongTurn=true 76 项通过。补齐正式保存入口审核检查、调整继续指令后常规 verify 75 项通过，长时项默认跳过。Python unittest discover -s deploy/scripts 37 项通过。云端首次回放 Neon 85 秒超时，已加独立备用审核，常规 Java 76 通过、1 长时跳过，Python 38 通过。

## 2027-01-02 R-014 长对话执行时限

云端主聊天出现 LIMIT。取消聊天默认 10 轮截断，总时限从 10 调整为 20 分钟，连续 2 分钟无事件仍超时。离线 clean verify -DlongTurn=true 共 74 项通过，无跳过。使用模拟模型连续完成 15 轮工具调用，第 16 轮正常回答，定时入口仍为 10 轮。部署状态以云端 RELEASE_MANIFEST 和连接日志为准。

## 2027-01-02 R-013 Gemini 通道诊断

飞书调研被识别为 EXPLORE，聊天助手却把缺少独立审核工具误判为服务异常。增加通道自检、当前回合分类证据和研究服务状态。Java 73 项通过，1 项跳过，Python 35 项通过。

## 2027-01-02 R-013 云端 Gemini 意图识别

隔离云端套接字用 Gemini Helium High 验证定义、查证假设、试跑规则、查询进度、续问和否定执行六条，均符合预期，耗时 7.0 至 8.9 秒。Java clean verify 73 项通过，1 项可选长轮次跳过。Python 35 项通过。腾讯云发布 4de0334-20270102152153，飞书长连接正常。单独进程加载线上 JAR，使用合成飞书事件、临时 SQLite 和替身发送器，调用真实 Gemini。自然语言试跑识别为 BACKTEST，重复投递只登记一次，随后问是否跑完识别为 STATUS 并读到排队状态。未向真实聊天发消息，未提交生产研究任务。

## 2027-01-02 R-012 云端 Gemini 研究规划

腾讯云发布 ce5b62c-20270102150131。Maven 离线 clean verify 73 项通过，跳过可选长轮次 1 项。deploy/scripts 下 python -m unittest discover 34 项通过。

真实研究套接字提交 512890 近五年、收盘低于 20/60 日均线 5%、次日买入、模拟本金一万分五份、冷却 20 日。Gemini Neon XHigh 首次 90.66 秒，重复任务 0.17 秒，完整响应相同。原管理页 /api/research 分别读到 54069dc3ed6c31b9cdf60b82 与 9846a4b7c87b42f0d9d70e6e 各一条，实际模型正确。两组的策略与持有指标均与 R-011 对照完全一致，仅验系统一致性。另用临时进程隐藏 Gemini 套接字，真实 MiniMax M4 完成方案生成。飞书长连接正常，未发消息，未验证手机端实收。

## 2027-01-02 R-011 飞书异步研究

直接研究任务已实现。离线 Maven clean verify 共 73 项，其中可选长轮次跳过 1 项。deploy/scripts 下 python -m unittest discover 31 项通过。独立脚本用替身行情与保存服务，在第二组启动时强制退出，再启动两次，方案仅生成一次，两组各保存一次。Java 为数据库重建与租约接管测试。手机实收未验。

腾讯云发布 f2589e2-20270102130421，飞书长连接 connected，study_jobs 表已创建。以 quant-feishu 用户两次向 /run/quant-study.sock 提交相同任务号和 512890 的 20、60 日均线研究。首次 MiniMax M4 耗时 16.24 秒，重放 0.15 秒，响应相同。原管理页 /api/research 分别读到 5a23a4959f0c4c239e41485f、9a4113ee52722e251d87768b 各一份，未参赛、未授权交易提醒。本次直接调用研究服务，未向生产任务表注入任务，未向飞书发消息。

## 2027-01-01 R-005 任务主备模型

[路由规则](TASK_MODELS.md)已在本地实现。Java 53 项、my-quant 87 项、研究脚本 18 项通过，含真实 SDK 访问本机模拟 HTTP 429 和验证请求思考档位。按任务设置六类主备，详细选型小样本见路由规则。腾讯云向两个模型分别发送独立合成请求均获 HTTP 200 和非空回复。已推送并发布 MiniHarness d1f418d 和 my-quant f808a02，发布号 d1f418d-20270101170358。新进程飞书长连接已连接，旧端停用。研究检查、沙箱、保存和面板读回通过。独立云端进程实测 QUANT、STUDY 主模型均返回 OK，注入 HTTP 429 后分别由 MiniMax M4 High 和 Kimi K3.1 Pro High 真实返回 OK。未对飞书在线会话注入故障，未发测试消息。

## 2026-12-31 云端交付复核

- Java 21 生产应用 38879df，研究端 7eb8925。旧 Python 和 Mac 接收端保持禁用。只对绑定本人私聊处理消息。OpenCode Go 主助手和量化接口已完成独立在线调用。
- 观察提醒自然发送 22 条，收到两次继续提醒回调。单项控制、重复反馈、部分成交余额在本地回归。首个自然盘前及本人文字发起研究到机器人回信仍待验证。
- 研究查询、隔离沙箱和计分 socket 已上线。发布脚本真实保存并从原面板读回，异常回滚实测。代理回测拒绝正式计分，不开交易提醒。
- Maven clean verify 35 项，计分与沙箱 unittest 12 项，研究分支 74 项通过。下方为早期阶段记录。

## 方案 C · 2026-12-31（服务器只读感知 + 离线隔离 Python 沙箱代码与 25/25 离线验收完成，待云端部署）

- **新增能力**：
  - 云端权限分离套接字模板与脚本：`deploy/quant-inspect.socket` / `deploy/quant-inspect@.service` / `deploy/scripts/quant_inspect.py`（确定性只读宿主机状态与 `/data/quant-history15` Parquet 元数据目录）；`deploy/quant-sandbox.socket` / `deploy/quant-sandbox@.service` / `deploy/scripts/quant_sandbox.py`（`DynamicUser=yes` + `PrivateNetwork=yes` + 只读数据挂载 + 零密钥 + `512M` 内存与超时限制的临时 Python 3.11 沙箱）。
  - Java 21 工具层：`UnixJsonClient` + `ServerSandboxTools`（`server_status`、`quant_data_catalog`、`quant_python_sandbox`），仅挂载于 `AgentFactory` 的 `CHAT` 入口；同步更新 `bots/main/AGENTS.md` 与 `deploy/deploy-tenchcloud.sh`。
- **离线验证**：`python3 -m py_compile` 语法检查通过；`mvn -o clean verify` **25/25 通过**（含真实 Unix Domain Socket 往返、超时钳制、`CHAT`/`SCHEDULED` 工具可见性隔离）。
- **待验证**：在 `tenchCloud` 执行 `bash deploy/deploy-tenchcloud.sh tenchCloud` 完成上云，并实测云端套接字隔离与真数据回测。

## R-001 & 架构性能优化 · 2026-12-30（21:50 完成重构、离线 19/19 与腾讯云 2C4G 切流）

- **架构与代码落地**（详录见 [HARNESS_REFACTOR_PLAYBOOK.md](HARNESS_REFACTOR_PLAYBOOK.md)）：
  - 剥离原分布式练习包（`mq/pricesync/task/delivery`）至 `advancedJava/jdk17`，移除 MySQL/MyBatis-Plus/RocketMQ 依赖；
  - 落地单库 SQLite WAL 持久化层（`SqliteDatabase`、`SqliteAgentStateStore` 含 CAS 乐观锁与旧 JSON Base64URL 迁移、`AgentEventStore` 异步批量与索引裁剪、`FeishuMessageDedupStore`、`ScheduledTaskStore`、`MemoryEvolution`）；
  - 落地按 `(botId, EntryKind)` 复用长生命周期 `ReActAgent`、`WorkspacePromptMiddleware` 动态画像注入、`SessionTurnCoordinator`（`LocalSessionTurnGate` + 排队上限 + 超时）、`ToolResultEvictionMiddleware` + `CompactionMiddleware` + `RepeatedFailureGuard`、`Phaser` 在途排空优雅停机；
  - 落地 `AppCredentials` systemd `LoadCredentialEncrypted=quant-feishu` SHA-256 绑定校验、`FeishuAccessGuard` 自动白名单、`LogSanitizer` 脱敏与 `QuantResearchTool`（Java 21 Unix Domain Socket 直连 `/run/quant-idea.sock`）。
- **离线测试验证**：`mvn -o clean verify` **19/19 通过**（含 R-001 A1–A6、排队上限/超时、大结果卸载、乐观锁 CAS、16 虚拟线程 WAL 压测、飞书去重竞态、加密凭据防篡改与 Unix Domain Socket 回测测试）。
- **腾讯云 2C4G 实机基准与上线**（`tenchCloud`，OpenCloudOS 9.4，TencentKonaJDK 21.0.12）：
  - 离线对比（`ws.enabled=false`）：基线 Fat JAR 启动 **4.606s / RSS 210 MiB / 31 线程** → 解包 + AppCDS + `-Xmx256m -XX:+UseSerialGC` 启动 **2.384s（-48.2%）/ RSS 181 MiB / 24 线程**；
  - 线上切换：已停用并禁用 `quant-feishu.service`（systemd `Conflicts=` 互斥防双连），启用 `miniharness-feishubot.service`，实测带真实飞书 WebSocket 握手启动 **2.837s**，常驻 cgroup 内存 **201.7 MiB**（0B swap，整机剩 1.7 GiB），`allowlistRestricted=true`，`127.0.0.1:8080/monitor.html` 与 `/api/events` 返回 HTTP 200，以 `quant-feishu` 身份调用 `/run/quant-idea.sock` 返回真实回测结果。
- **尚未验证项**：手机飞书客户端向小飞实际发送普通聊天、连续追问与公开 ETF 回测指令的真人往返核验，以及超过 40 条消息后的真实模型摘要压缩质量。

## R-004 · 2026-12-30（16:56 云端飞书切流完成）

飞书接收端已从 Mac 迁至 `tenchCloud` 的 `quant-feishu.service`（`enabled/active`，Mac 本地 `com.chinazhouwy.my-quant-reminders` 已停用并禁用），手机飞书不再依赖 Mac 在线。当前运行路径为：飞书 → 云端 `quant-feishu.service`（`User=quant-feishu`，`LoadCredentialEncrypted=quant-feishu`，不能读取 `/etc/quantlab/llm.env`）→ Unix 套接字 `/run/quant-idea.sock`（`quant-idea.socket`）→ 按需单元 `quant-idea@.service`（`DynamicUser=yes`，读取 `/etc/quantlab/llm.env`，不能读取飞书凭据）→ MiniHarness `QuantResearch` → `research.ideas`（移除 `ARENA_LLM_*`）→ `/var/lib/quant-research-ideas` → 原工作台 `/api/research`。资源限制为 560 MB、80% 单核和 90 秒；`quant-feishu.service` 限制 430 MB。旧教学程序 `miniharness-reference` 与 `miniharness-assistant` 保持停用，相关 Jackson 库供量化入口复用。

验收：`my-quant` 122 项单测通过；云端 `quant-idea.socket` 实测 OpenCode Go `deepseek-v4.1-flash-fast` 与引擎跑通（工作台可见“联调”一条，2021-12-27 至 2026-12-25，网格期末 14625.38、持有 15665.02 元）；云端 `quant-feishu.service` 已核实 WebSocket 在线（`health.json` `websocket: true, enabled: true, error: null`），且已对 16:52 本人私聊“你好”完成云端回复与回读核验。手机飞书实际发送“回测...”的真人往返及 12 月 25 日后的行情更新仍待验证。

复查命令在 my-quant 运行 .venv/bin/python -m unittest discover -s tests。Java 只编译 ModelConfig 和 QuantResearch（javac --release 17），没有启动整个 Spring 应用。复盘问题：为何将消息去重和结果持久化分别放在两端？

[项目目标](../README.md) · [需求](REQUIREMENTS.md) · [架构](ARCHITECTURE.md) · [路线图](ROADMAP.md)

## 当前正在澄清需求

[R-001](../specs/001-agent-lifecycle/spec.md) 已整理为独立规格。待确认同一聊天的第二条消息排队还是提示稍后重试。确认后对照 AiConfig、AiReplyService.run 和 AgentFactory.create 评审生命周期方案。A1–A6 均未运行，未修改主应用业务逻辑。

## 2026-12-12　整理基线

**目的**　默认构建只交付自己维护的飞书助手。保留可单独运行的参考助手和可构建的旧前端。验收时检查入口、依赖、资源与运行行为。

| 检查 | 运行方式 | 观察结果 |
|---|---|---|
| 主应用 | `mvn -o clean verify`，检查 JAR 的 MANIFEST.MF 和条目 | 构建通过，入口为 FeishuBotApplication，含 monitor.html。未包含 reference 包或资源、H2、HikariCP、MyBatis、Spring JDBC。应用没有测试，Surefire 输出 No tests to run |
| 参考应用 | `mvn -o -f study/reference/pom.xml clean package`，再执行 `bash study/reference/build-reference.sh` | 构建通过，入口为 ReferenceServer。仅包含两个复用的飞书类 ModelConfig 和 DeepSeekWebTools，无飞书启动类或 oapi-sdk |
| 本地启动 | 在临时目录分别用 java -jar 和解压后的 classes:lib/* 启动。使用假模型配置、回环地址和临时端口 | 两种方式的 GET / 和 GET /guide 均成功，页面与更新后的源码路径可读。未调用模型或连接飞书 |
| Studio | 在临时副本离线运行 `bash study/studio/build-studio.sh` | vue-tsc 和 Vite 构建通过。旧后端缺失，未验证页面联调 |

构建使用本机 JDK 25，主应用目标 Java 21，参考助手目标 Java 17。参考助手首次拆分时测试编译阶段错误地扫描了整个飞书源码目录，已将复用源码的范围限定在主编译阶段。未重新部署云端或改变运行数据。原有六个学习模块没有改动，本轮未运行其测试。

## 后续记录口径

每次按需求编号补充对应验收项、亲写代码与源码版本、测试命令、故障输入、实际结果、审查结论、剩余风险及一道面试追问。只有能复现的场景标记为已验证。参考助手的[历史运行记录](../study/reference/README.md)单列。当前没有主应用多机容灾、百万级吞吐、自动纠偏或逐工具恢复的验证结论。

## 2026-12-22　分布式任务执行器

**字段调整**　旧库已执行 `migrate-claim-fields.sql`。执行领取、核验领取、发送前登记分别计数。已逐列核对三张表的 30 条中文注释，均与建表脚本一致。运行 `mvn -f app/feishubot/pom.xml -Dgroups=live -DexcludedGroups= test`，MySQL 集成测试 6/6 通过，含一次执行领取、两次核验领取的断言。下游使用测试替身。

**范围**　在 `app/feishubot` 新增 `task` 包，使用 `task` MySQL 库实现短事务领取、租约续期、epoch 接管、稳定幂等键派发、未知结果核验、人工收口和事件轨迹；持久层使用 MyBatis-Plus，简单增查走 `BaseMapper`，带锁和 CAS 条件 SQL 通过 Mapper 的 `@Select/@Update` 注解维护；现有 `schedule` 包未改动。

**验证**　`MYSQL_PASSWORD=... mvn -f app/feishubot/pom.xml -Dgroups=live -DexcludedGroups= test`，6 个真实 MySQL 场景通过：并发领取、租约过期接管与旧执行者拒绝、超时后只查询不重发、明确未受理后同幂等键重试、核验耗尽转人工并人工重试、中文数据与表注释往返。测试使用 `TaskDeliveryClient` 替身，未连接真实短信或推送渠道。

**边界**　`TaskDeliveryClient` 必须实现幂等发送、Fencing Token 拒绝和确定性查询；默认 `miniharness.task.enabled=false`，未提供真实外部适配器。数据库表已创建，测试结束后任务表为空。

## 2026-12-23　R-002 调度模块独立

Claude Code 使用 DeepSeek V4.1 Flash Fast 编写，Codex 审核、纠正映射并补充测试。当前实现仅保留 `task_jobs` 的 12 个字段。12 月 22 日的三表测试是历史结果。未迁移原数据库，未改动飞书定时任务。

在 `app/feishubot` 执行 `mvn -o clean verify` 成功。按 [README](../app/feishubot/README.md#分布式任务调度) 单独运行 live 测试，在 MySQL 8.4.11 独立空库中通过 10/10。临时副本将五线程争抢用例重复 50 次，连同其他 9 例通过 59/59。通过 SQL 模拟租约过期，手动触发轮询和心跳。未模拟真实长 GC、跨机器故障或百万任务负载。

面试追问　同一执行机重新领取后，旧线程为什么不能写回成功？外部副作用还需要哪些业务保证？

## 2026-12-23　R-003 外部调用

Claude Code 起草独立的 `delivery` 包，Codex 审查并修正并发处理与测试。每次发送前独立提交记录，外层事务回滚不会撤销发送。只有确认原发送线程停止后才能用 `reconcile` 核验遗留的 `IN_FLIGHT`。后续查询与重试由业务再次调用触发。无查询能力时记录 `MANUAL` 并停止自动处理，未实现人工操作界面。

在 `app/feishubot` 目录执行 `mvn -o verify` 构建成功，默认排除 live。另设 `DELIVERY_TEST_URL` 指向本机独立的 `jdbc:mysql://127.0.0.1:端口/delivery_test`，设置 `DELIVERY_TEST_USER` 与 `DELIVERY_TEST_PASSWORD`，执行 `mvn -o -Dgroups=live -DexcludedGroups= -Dtest=DeliveryMySqlTest test`。MySQL 8.4.11 与模拟渠道 10/10 通过，含五线程并发首发及重试、超时查询、外层回滚、旧查询迟到。测试通过异常模拟发送中断，未杀进程或调用真实渠道。

面试追问　为什么查询结果暂时为空时不能判定发送失败？

## 2026-12-23　R-003 多步骤外部调用

Claude Code 实现，Codex 审查并测试。业务在执行到某一步时指定稳定的步骤编号。首次登记生成 UUID，重跑时通过业务编号与步骤编号查找历史响应。步骤顺序与后续参数由业务处理器决定。新版建表脚本用于空库，未迁移旧数据。

在 `app/feishubot` 执行 `mvn -o verify` 构建通过。沿用上节的独立库配置和 live 命令，MySQL 8.4.11 配合模拟渠道 14/14 通过。核对了表的 12 个字段、流水号主键和业务步骤联合唯一索引。覆盖按需创建、前一步响应复用、同一动作多次执行、跨业务隔离、并发首发与重试、超时查询和迟到结果。未调用真实渠道。

面试追问　为什么重新执行时不能根据当前循环下标重新分配步骤号？

## 2026-12-23　R-002 周期计划、批量领取和提前预留

Claude Code 编写调度逻辑，Codex 审核、修正时区计算、精简定时唤醒并补充测试。配置和升级 SQL 见[调度说明](../app/feishubot/README.md#分布式任务调度)。

在 app/feishubot 运行 `mvn verify`，3 个基础示例通过。使用本机隔离的 MySQL 8.4.8 运行 `mvn -Dgroups=live -DexcludedGroups= -Dtest=TaskEngineMySqlTest,DeliveryMySqlTest test`，调度 16/16、投递 15/15 通过。验证了同一计划并发生成、整批领取 100 条、预留失效接管和一次轮询后到点唤醒。以同进程并发线程模拟执行机，未做多机故障演练或百万级压测。

面试追问　为什么预留时不增加执行次数？预留机器失联后，其他机器最早什么时候可领取？

## 2026-12-24　R-002 批量续租

心跳将本机执行快照传给 `renewBatch`。在 feishubot 运行 `mvn verify`，3 个示例通过。运行 `mvn -Dgroups=live -DexcludedGroups= -Dtest=TaskEngineMySqlTest,DeliveryMySqlTest test`，隔离 MySQL 8.4.8 上调度 17/17、投递 15/15 通过。SQL 日志确认 100 条有效任务只需一条 UPDATE，部分失效时增加一条 SELECT。同一任务的新旧任期混合时只移除旧任期。另用临时模拟测试验证数据库异常后保留快照。未做多机压测。

面试追问　更新行数不足时，为什么不能只用任务 ID 判断要移除哪个快照？

## 2027-01-01 飞书财经搜索

- 未配置独立 DeepSeek Web 密钥时，主助手和子助手用东方财富站内检索和限定域名的正文读取。主模型仍使用 OpenCode Go。不会向检索方发送模型凭据。关键词会发往东方财富，仅限公开主题。
- 旧工具清单不能证明当前工具已注册。验收要核对同一会话的工具事件、正文、媒体、日期和链接。隔离测试提问“研究下拥挤度这个概念，怎么定义”，候选包实际检索三次、读取两篇正文，含财联社 2026-12-19 文章。没有模拟飞书入站。
- 站内检索依赖公开页面结构，不能覆盖全网、付费研报与任意 URL。若无结果或原文不可读，按实际工具结果说明限制。
- 上线隔离验证发现模型有时遗漏链接。按单次 RuntimeContext 记录成功读取的东方财富正文链接，回复去重补齐。40 项测试通过，隔离会话用原问题取得两条原文链接。

## R-006 飞书回复模型标识

本地 Java 54 项、研究脚本 18 项通过，包含主备切换、定时回复、卡片横线。沙箱工具补充累计因子、数据时点、复跑与保存要求，提示本身不保证研究入库。

## 2027-01-01 飞书研究轮次复核

聊天主模型改为普通 DeepSeek V4.1 Flash High。云端用现有研究客户端发合成请求获 OK。Java 55 项、Python 18 项通过，含连续调用工具触顶后下一轮无误标。聊天实际注册 17 个工具，包含 web_search 和 spawn_agent，未注册 Antigravity。Mac 独立执行过一次 Gemini 方案复核，不代表机器人已有该工具。

## R-007 本人私聊账本
Java clean verify 56 项，deploy/scripts 目录 unittest discover 19 项通过。覆盖本人及非本人、绕开模型、缺失日期、按平台取最新、重复与冲突回滚。手机实收待验证。

## R-008
本地 56 项 Java 与 20 项 Python 测试通过。用户侧邮件收取及附件解密留在本机。重放既有对账单未重复入库。云端行情试算成功，非平台自动登录。

## R-009 飞书运行标识
飞书本人原消息的 Typing 表情已通过真实接口添加、查询及撤回。Java clean verify 56 项通过，离线测试含去重、权限、正常撤回、模拟超时撤回和通知。未重放用户任务。

## R-010 长回合继续执行
Java clean verify -DlongTurn=true 59 项通过。使用真实 SDK 与模拟模型，首步等待 104 秒再调用一次工具，第二步等待 20 秒后返回。覆盖首包前备用超时有限重试、部分输出后禁止重放。

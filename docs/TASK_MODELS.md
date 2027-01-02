# R-005 · 任务主备模型

## 2027-01-02 R-013 Gemini 通道诊断

发「Gemini 状态」可用本次意图调用做自检。状态消息由程序生成，不调用普通聊天模型。分类、规划、独立复核是三个不同环节。尚无独立的 Gemini 审核工具。

## 2027-01-02 R-013 云端 Gemini 意图识别

本人绑定私聊的自然语言先由云端 Gemini Helium High 分类，只传当前文本，不附历史或持仓表。账本命令、提醒控制、明确的研究进度和带代码的直接研究先走既有路径。疑似私密输入由规则拦截，无法覆盖所有表述。语义分类约增加一次调用，CLI 限时 18 秒。它只决定分流，飞书标题继续显示最终答复或回测方案的模型。

面向飞书机器人拥有者。一个任务沿用一对模型，不需要在对话里指定模型。模型不能修改路由、选择其他供应商或提升工具权限。2027-01-01 已在腾讯云发布，版本 d1f418d / f808a02。

## 选择顺序

先查定时任务 UUID 的专属设置，再查职责配置，最后用默认组合。模型 ID 后的 # 指定请求思考档位。未指定时保留提供方默认值。调用时模型 ID 和 reasoning_effort 分开发送，缓存按二者共同区分。同一个模型的两种档位不能互为主备。其他供应商的原始单模型保持不变。生产助手由腾讯云独立运行。手机飞书直达云端，研究调度、模型调用、回测、记忆和提醒均不依赖个人电脑。开发工具不参与生产路由，也不作为备用执行节点。

|职责|变量标识|主模型|备用|
|---|---|---|---|
|飞书聊天|CHAT|deepseek-v4.1-flash#high|minimax-m4#high|
|定时复盘|SCHEDULED|minimax-m4#high|deepseek-v4-pro#high|
|委派子任务|SUBAGENT|minimax-m4#high|glm-5.3#high|
|记忆整理|MEMORY|deepseek-v4.1-flash-fast#high|minimax-m4#high|
|结构化参数解析|QUANT|deepseek-v4.1-flash-fast#high|minimax-m4#high|
|公开 ETF 自主研究|STUDY|Google Antigravity · Gemini Neon XHigh|minimax-m4#high → kimi-k3.1-pro#high|

短解析输出预算 2400 tokens，研究保留 7500。判断依据是短输出预算可能先被推理用完。高档仅用于需要再分析的任务。模型接受参数不保证内部推理行为相同。每轮只在可重试故障时切换，答错、格式异常、超出生成预算均不会自动花第二份额度。

每种职责使用 MINIHARNESS_名称_PRIMARY 和 MINIHARNESS_名称_BACKUP。每个字段可分别覆盖，主备不得相同。专属任务使用现有定时任务 UUID，将连字符改成下划线并大写，值依次为主备模型。示例仅说明配置格式。

```ini
MINIHARNESS_SUBAGENT_PRIMARY=deepseek-v4-pro#high
MINIHARNESS_SUBAGENT_BACKUP=deepseek-v4.1-flash-fast#high
MINIHARNESS_TASK_7ABF1357_1111_4444_ABCD_FFFFFFFFFFFF=deepseek-v4-pro,deepseek-v4.1-flash-fast
```

配置只读进程环境变量。三个服务 miniharness-feishubot、quant-idea@、quant-study@ 各自读取对应环境。Java 在启动时装配，Python 在请求时读取。只填写本账号可调用的模型 ID。语法检查不判断套餐权限。任务重建后 UUID 会变化。专属设置只替换对应定时任务的主 Agent，子任务按自己的职责配置。普通行情观察、计分和执行回测的代码不调用模型。

## 失败边界

AgentScope Java 2.1.0-beta2。AiReplyService 通过 Reactor Context 把回合状态传给 TaskModel，同一回合按职责独立记录是否已切换。AgentFactory 缓存仍按机器人和入口隔离。主流首个事件前出现 408、429、5xx、连接失败或首包等待超过45秒时，备用接收原消息与工具定义。已经有事件后出错，直接报错。下次独立运行重新使用主模型。应用不会重新执行整轮工具，无法保证供应商对超时的请求未计费。

公开 ETF 研究先通过 /run/quant-gemini.sock 调用腾讯云 orca-dev 的 agy-cloud。该用户需预先完成 Google 登录。quant-feishu 不读取 Google 凭据。CLI 通过标准输入接收公开策略，禁用文件、终端、网络工具与 MCP。请求由 Google 处理，CLI 可能保留公开研究会话。研究上下文不得包含账本、个人信息或密钥。输入检查是启发式的。

Gemini 规划限时 230 秒。临时不可用时改用 OpenCode Go STUDY 路由，后者单次请求限时 45 秒。计划格式或表达式无效时由 OpenCode Go 尝试一次纠错。明确不支持的规则直接停止。沙箱失败不换模型。展示的是最后生成有效方案的模型。已有断点继续使用原方案。需要停用 Gemini 时从 quant-study@.service 移除 QUANT_GEMINI=1 并 daemon-reload。普通聊天、子任务和 QUANT 不经此通道。

## 核验与发布边界

本地 Maven 在 app/feishubot 下执行 clean verify。Python 分别在 deploy/scripts 和 my-quant 工作树执行 unittest discover。重点覆盖同一会话切换、跨任务隔离、HTTP 429、首包后失败、工具只创建一次、落库模型名和两边失败。腾讯云新进程已连接飞书。独立进程验证 QUANT 和 STUDY 主模型成功，并模拟主模型 429 后请求实际备用模型成功。未在本人飞书会话注入故障。发布时需一起更新 Java、my-quant 的 research/chat_agent.py 和 deploy/scripts/quant_study.py，避免参数版本不一致。

复盘问题：为什么不在整个 Agent 外层重试？工具可能已经写入定时任务。重试边界越过工具会造成重复副作用。


## 选型依据与限制

2027-01-01 用同一 OpenCode Go 入口做合成工具调用，无真实持仓数据。每项只测一次，不能当作稳定排名。记录通过条件为恰好一次指定工具调用且参数精确匹配。顺序、格式也可能导致不通过。

|模型与档位|计算损失 850 tokens|回测时点审查 1550 tokens|代码去重 1600 tokens|
|---|---|---|---|
|DeepSeek V4.1 Flash Fast low|通过|用完预算未通过|用完预算未通过|
|DeepSeek V4 Pro high|通过|用完预算未通过|未测|
|GLM 5.3 high|通过|用完预算未通过|通过|
|MiniMax M4 medium|通过|通过|通过|
|Kimi K3.1 Pro high|通过|通过|通过|
|Qwen4 Max high|通过|未通过|通过|

回测题要求识别盘中未知的 ETF 收盘、尚未公告的净值、未发生的美国收盘、复权和现金分红重复计算，同时保留次日开盘成交。3500 tokens 补测 MiniMax M4 low 通过，Flash Fast low、GLM 5.3 low、DeepSeek Pro high 均未通过。不同档位与预算的结果不得直接归因于模型能力。研究优先使用 MiniMax，Kimi 留给故障替补。若研究结论存在分歧仍需人工复核。

本地 OpenCode 的默认工作和编程使用 Go GLM 5.3 high，规划用 Go MiniMax M4 high，标题和摘要用 Go Flash Fast high。已实测 build 和 plan 新会话的提供方、模型、档位。旧会话、插件及项目显式配置可覆盖全局选择。未更改账户超额付费选项。参考 [OpenCode 模型档位](https://opencode.ai/docs/models/) 和 [Go 套餐](https://opencode.ai/console/go)。

## R-010 长聊天处理
聊天与子 Agent 请求首次切换到备用后，备用首包最多等 30 秒。若首包前超时，仅重试该推理一次，仍最多等 30 秒。主请求首包上限 45 秒。失败请求可能单独计费。一旦收到流式事件，不重放推理或工具。聊天连续两分钟无 Agent 事件时取消，单次最多十分钟，定时任务仍最多两分钟。

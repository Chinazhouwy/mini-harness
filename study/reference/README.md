# MiniHarness 工作助手

[打开个人助手](https://zhouwy.top/miniharness/) · [真实周报处理记录](https://zhouwy.top/miniharness/#a2a97847-0a2f-4ff7-a10d-29203c181ce2) · [逐项知识点索引](src/main/resources/reference/guide.md) · [线上阅读](https://zhouwy.top/miniharness/guide)

原飞书服务保留。这个独立入口使用网页收发消息，通过同一模型配置和已有搜索工具为个人会话提供文件整理、任务调度、复核与记忆服务。只有参考包被扫描，部署包不包含飞书凭证。代码放在 study/reference，单独构建，未注册到根工程的默认模块或 study profile。

## 先使用，再读源码

1. 在“我的助手”里上传 UTF-8 的 Markdown 或文本周报。点击文件旁的“问助手”，让它提炼待办，保存到“下周计划.md”。检查输出中的事实和申请卡片，确认后从文件面板下载。
2. 在记忆面板填写“汇报时先给结论，再列行动项”。要求助手委派独立复核，展开执行记录查看工具名、复核完成和后续模型调用。
3. 点“定时”安排下一分钟的一次性任务，明确指定文件名和产出。页面可以关闭。回来后在原对话或动态查看结果。定时触发会调用真实模型，重复任务请按需暂停。
4. 点击“导出会话”。后台将此前已完成的记录导出为 CSV，文件出现在原会话。这个功能不调用模型。

## 一条请求的代码路径

```mermaid
flowchart TD
    UI[网页版] --> API[AssistantApi]
    API --> W[(work 待执行)]
    J[jobs 定时定义] --> F[WorkQueue.fireDue]
    F --> W
    W --> Q[TaskWorker.poll + WorkQueue.claim]
    Q --> A[BotAgents.execute]
    A --> C[历史与上下文压缩]
    C --> R[ReActAgent + DeepSeek]
    R --> T[WorkspaceTools]
    T --> R
    T --> S[只读复核助手]
    T --> P[本轮待确认提案]
    A --> E[后台 CSV 导出]
    R --> D[WorkQueue.finish]
    E --> D
    P --> D
    D --> H[(回复与待审批记录)]
    H --> UI
    UI --> X[Workspace.decide]
    X --> J
    X --> M[(文件与记忆)]
    D --> O[(outbox)]
    O --> I[WorkQueue.publish → inbox]
    I --> UI
```

| 先看哪个问题 | 类与方法 | 对照原飞书应用 |
|---|---|---|
| 容器如何装配 | [ReferenceServer.main / dataSource / mapper](src/main/java/com/chinazhouwy/reference/ReferenceServer.java) | FeishuBotApplication、AiConfig |
| 消息进入后怎么返回 | [AssistantApi.act / state / download](src/main/java/com/chinazhouwy/reference/AssistantApi.java) | FeishuBotListener、FeishuSender |
| 共享 Agent 如何隔离上下文 | [BotAgents.create / execute](src/main/java/com/chinazhouwy/reference/BotAgents.java) | AgentFactory、AiReplyService |
| 动态提示词、权限和可观测性 | [AssistantPolicy.onSystemPrompt / onActing](src/main/java/com/chinazhouwy/reference/AssistantPolicy.java) | AgentWorkspace、AgentEventStore |
| 文件、计划、搜索、复核与审批 | [WorkspaceTools.read / plan / search / review / propose](src/main/java/com/chinazhouwy/reference/WorkspaceTools.java) | FeishuTools、DeepSeekWebTools、ScheduleTaskTool |
| 为什么只有审批能产生写入 | [Workspace.decide / schedule / save](src/main/java/com/chinazhouwy/reference/Workspace.java) | 主动确认的记忆与任务操作 |
| SQL 如何形成页面数据 | [WorkspaceMapper](src/main/java/com/chinazhouwy/reference/WorkspaceMapper.java) 与 [schema.sql](src/main/resources/reference/schema.sql) | 当前助手专用的 H2 表和 MyBatis 查询 |
| 线程池、背压、扫描、心跳 | [TaskWorker.poll / heartbeat / process](src/main/java/com/chinazhouwy/reference/TaskWorker.java) | BotTaskScheduler |
| 条件抢占、代次、退避、通知一致性 | [WorkQueue.claim / finish / failure / publish](src/main/java/com/chinazhouwy/reference/WorkQueue.java) | 执行过程独立于 Cron 定义 |
| 网页消息交互 | [index.html](src/main/resources/reference/index.html) | 网页主动轮询，独立于飞书监控页 |

更详细的 15 个知识点、调用顺序和没有接入的技术见[学习索引](src/main/resources/reference/guide.md)。

## 本地启动

在仓库根目录使用 Maven 和 JDK 17+。参考应用的 [POM](pom.xml) 仅从飞书源码目录额外编译 ModelConfig 和 DeepSeekWebTools。按[模型配置示例](../../config/openrouter.example.properties)准备配置。相对路径 data/assistant.mv.db 以进程工作目录为准，请勿在 target 中保存长期数据。

```bash
mvn -f study/reference/pom.xml clean package
export MINIHARNESS_CONFIG="$PWD/config/openrouter.local.properties"
java -jar study/reference/target/reference-0.1.0.jar
```

本机访问 http://127.0.0.1:18874/ 。该应用本身无登录校验，仅监听回环地址。需要沿用云端 classes 和 lib 布局时，在 Maven 打包后用 Bash、unzip 和 tar 执行 [部署打包脚本](build-reference.sh)。

```bash
bash study/reference/build-reference.sh
# 产物为 study/reference/target/assistant.tgz
```

## 腾讯云部署

- HTTPS 路径 /miniharness/，Nginx 独立口令认证，转给 127.0.0.1:18874。未登录不能访问页面、下载或 API。密码没有写入代码库。
- 服务 miniharness-assistant.service，由 systemd 管理，使用独立动态用户。程序目录 /opt/miniharness-assistant，持久化目录 /var/lib/miniharness-assistant。配置 /etc/miniharness-assistant/model.properties 由 root 保管并用 LoadCredential 提供给服务。
- 查看状态用 systemctl status miniharness-assistant。看最近日志用 journalctl -u miniharness-assistant -n 80。升级前暂停触发并等待在途任务完成，停止服务后备份数据目录，替换程序再启动。不要在 H2 正写入时直接复制数据库文件。
- 单账号私有空间，通过房间区分上下文；登录人能查看所有房间。普通模型调用可能将消息和读取到的文件提交给模型服务。联网工具只适合公开资料。公开入口没有开放任意路径读取或通用 URL 抓取。
- 阿里云 Docker 和跨云挂载未参与线上事务。当前没有真实飞书推送、分布式数据库、跨主机调度、逐工具 Durable 续跑、二进制 Office 文件解析或多租户访问控制。

## 发布核对记录

2026-12-12 在腾讯云使用真实模型处理合成周报。两次相同请求只产生一份执行，重复审批返回冲突。文件保存、后台 CSV 导出、定时读取已保存文件、两条站内通知均已核对。服务重启后记录仍在。跨房间下载返回 404。初次复核遇到子 Agent 重试数配置错误，修复后再次通过网页调用，审阅助手返回了独立意见。示例会话保留两次调用的实际记录，任务为一次性，已结束。

未做多机压测、断电故障注入、长期压缩质量评测或外部 MQ 投递验证。任务失联后可能重新调用模型，需计入费用。

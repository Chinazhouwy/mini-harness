# 飞书 AI 助手

[返回项目规划](../../README.md) · [应用入口](src/main/java/com/chinazhouwy/feishubot/FeishuBotApplication.java)

当前后端使用 Java 21、Spring Boot 4.1.0 和 AgentScope Java 2.1.0-beta2。应用内按 Java 子包组织，不依赖 study 下的模块。以下命令从仓库根目录执行。

## 本地构建

```bash
mvn -f app/feishubot/pom.xml clean verify
```

AgentScope 版本由[应用 POM](pom.xml) 指定。原分布式练习模块（`mq`、`pricesync`、`task`、`delivery`）已迁移至 `advancedJava/jdk17` 的 `com.advancedjava.distributed.*`，本应用不再依赖 MySQL、MyBatis-Plus 与 RocketMQ。

## 连接飞书

1. 参照[模型配置示例](../../config/openrouter.example.properties)创建 `config/openrouter.local.properties`，填写模型名称、兼容 OpenAI 的服务地址和密钥。可用 JVM 参数 `-Dminiharness.config` 或环境变量 `MINIHARNESS_CONFIG` 指定其他路径，JVM 参数优先。
2. 参照[飞书配置示例](../../config/feishu.example.properties)创建 `config/feishu.local.properties`。也可以同时设置 `FEISHU_APP_ID` 和 `FEISHU_APP_SECRET`，它们优先于文件。不要把真实凭证放入示例或提交到 Git。
3. 在飞书开放平台启用机器人、配置收发消息权限、使用长连接订阅 `im.message.receive_v1`，发布到测试范围。
4. 完成上面的构建后，启动应用。启动会连接真实飞书并恢复已启用的定时任务，先检查本地任务和测试会话。

```bash
java -jar app/feishubot/target/feishubot-0.1.0.jar
```

给测试机器人发送一条普通文本，确认原会话收到回复。打开[本地监控页](http://localhost:8080/monitor.html)，按 traceId 检查接收、模型执行和发送结果。历史查询使用 `GET /api/events`，实时事件使用 `GET /api/stream`。事件和日志可能含对话、模型输入或工具结果，使用测试数据。

## 从一次对话读代码

| 顺序 | 入口 | 观察点 |
|---|---|---|
| 1 | [FeishuBotListener](src/main/java/com/chinazhouwy/feishubot/messaging/FeishuBotListener.java) | 接收消息、创建上下文、调用回复服务、发回原会话 |
| 2 | [AiReplyService](src/main/java/com/chinazhouwy/feishubot/bot/AiReplyService.java) | 选择 Bot，区分聊天入口和定时执行入口，通过 streamEvents 消费事件 |
| 3 | [AgentFactory](src/main/java/com/chinazhouwy/feishubot/bot/AgentFactory.java) | 装配 ReActAgent、JSON 会话状态、工具、子 Agent 和监控中间件 |
| 4 | [AgentWorkspace](src/main/java/com/chinazhouwy/feishubot/bot/AgentWorkspace.java) | 读取工作区与会话资料，构建系统提示词 |
| 5 | [MemoryEvolution](src/main/java/com/chinazhouwy/feishubot/bot/MemoryEvolution.java) | 聊天回复发送成功后记录待处理内容，后续整理记忆 |
| 6 | [AgentEventStore](src/main/java/com/chinazhouwy/feishubot/monitor/AgentEventStore.java) | 在执行期间采集模型与工具事件，支持查询和实时观察 |

## 当前恢复边界

- [BotTaskScheduler](src/main/java/com/chinazhouwy/feishubot/schedule/BotTaskScheduler.java) 使用进程内 ThreadPoolTaskScheduler。任务定义及启停状态保存在 `data/feishubot/scheduled-tasks.json`。启动时按当前时间重建计时器，停机期间错过的触发没有自动补跑保证。
- JSON 会话状态可以接续历史。能否从某次工具调用中断处恢复，需要单独验证。对已发送但响应丢失的消息，不能仅凭本地状态认定发送失败。
- 监控事件用于观察和排查。它们没有承担多实例抢占、执行权隔离或外部业务去重职责。

## 已迁出的分布式练习模块

原 `mq`、`pricesync`、`task`、`delivery` 及 `business` 综合示例已迁移至 `/Users/chinazhouwy/doc/code/advancedJava/jdk17` 下的 `com.advancedjava.distributed.*`（说明与运行方式见该目录下的 `README.md`）。

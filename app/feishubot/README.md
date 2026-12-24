# 飞书 AI 助手

[返回项目规划](../../README.md) · [应用入口](src/main/java/com/chinazhouwy/feishubot/FeishuBotApplication.java)

当前后端使用 Java 21、Spring Boot 4.1.0 和 AgentScope Java 2.1.0-SNAPSHOT。应用内按 Java 子包组织，不依赖 study 下的模块。以下命令从仓库根目录执行。

## 本地构建

```bash
mvn -f app/feishubot/pom.xml clean verify
```

需要 Maven 能解析 [根 POM](../../pom.xml) 指定的 AgentScope 快照。默认构建运行三个基础示例，排除需要连接 MySQL 的 `live` 测试。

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

## 基础用法

先看每个示例里的 `@Test` 方法，再看下面的业务实现。

- [TaskExampleTest](src/test/java/com/chinazhouwy/feishubot/task/TaskExampleTest.java) 提交通知，手动触发一次轮询，由 `PrintNotice` 处理并返回成功。
- [DeliveryExampleTest](src/test/java/com/chinazhouwy/feishubot/delivery/DeliveryExampleTest.java) 对同一订单的第 10 步调用两次，模拟短信只发送一次。
- [SmsNoticeExampleTest](src/test/java/com/chinazhouwy/feishubot/business/SmsNoticeExampleTest.java) 用业务处理器串联调度和投递，发送超时后再次调度只查询原流水。

三个示例都可在 IDE 中直接运行。使用内存数据和模拟短信渠道，无需启动 MySQL 或配置环境变量。在 `app/feishubot` 目录运行全部示例：

```bash
mvn test
```

## 分布式任务调度

`task` 包只负责数据库调度。原有 `schedule` 包继续处理飞书 JSON 定时任务。新版[建表脚本](src/main/resources/task/schema.sql)适用于空库，无法升级旧三表结构。旧库未迁移前保持轮询关闭。

1. 调用 `TaskJobService.submit` 提交任务。传入 UTC 执行时间，留空表示立即可领。最大次数包含首次领取，按任务指定值、应用配置 `miniharness.task.default-max-execute-count`、数据库默认值 3 的顺序取值。
2. 每个节点注册相同的 `TaskHandler` 类型集合，设置 `miniharness.task.enabled=true` 后启动轮询。缺失处理器会使该任务失败。默认租约 30 秒，每 10 秒将本机执行中的任务放在一条 SQL 中批量续租。更新行数不足时，按任务 ID、执行机和任期批量复查，只移除失效快照。业务结果仍逐条回写。每次领取或接管时按数据库时间计算执行截止时间，默认 5 分钟（`miniharness.task.execution-timeout-millis=300000`）。初始租约和续租均不能超过该时间。到期后旧执行机失去执行权，业务线程仍需自行处理调用超时。
3. `TaskEngine` 优先接管过期任务，再领取到期任务。领取事务提交后才调用处理器。`SUCCESS`、`FAILED` 结束任务，`RETRY` 或处理器异常回到 `WAITING`。独立扫描将到期且次数耗尽的等待任务、租约过期且次数耗尽的运行任务转为失败。
4. `fencing_token` 在同一任务内递增，只约束调度表续租和回写。业务处理器自行处理外部调用结果，尤其要防止超时后重复产生副作用。

### 每天上午 9 点执行

注册计划时调用一次。示例使用 Spring 六段 Cron，按上海时区计算，数据库时间统一为 UTC。

```java
plans.create("PRINT_NOTICE", "早间通知", 3, "0 0 9 * * *", "Asia/Shanghai");
```

`plans` 是 Spring 注入的 `TaskPlanService`。每次调用 `create` 都会新建一条计划。轮询时，执行机锁住 `task_plans` 的计划行，创建任务和推进下次时间在同一事务内完成。停机期间尚未生成的多轮任务合并补一次，已生成的任务保留。

### 批量领取和提前预留

`miniharness.task.batch-size` 默认 20。举例设置 `miniharness.task.batch-size=100`，`miniharness.task.prefetch-millis=30000`。每台机器可预留未来 30 秒内的任务，窗口设为 0 关闭预留。各实例应使用不同的 `worker-id`，留空时自动生成。

预留时任务保持 `WAITING`，不增加执行次数。到点后按数据库时间复核，再批量领取。每次实际领取的条数还受空闲并发数限制，默认 `concurrency=5`。预留最晚在计划时间后 1 秒或当前租期结束时失效，取两者较早时间。机器失联后其他节点可在预留失效后接管。本地唤醒和周期轮询都可能有延迟。

已有单表版 `task_jobs` 且尚无截止时间字段时，停掉旧版执行机后执行一次。存量运行任务按原租约到期，新执行机接管时设置截止时间。

```sql
ALTER TABLE task_jobs ADD COLUMN execution_deadline DATETIME(3) NULL AFTER lease_expires_time;
```

已有单表版还需新增预留索引，并执行[建表脚本](src/main/resources/task/schema.sql)中的 `CREATE TABLE IF NOT EXISTS task_plans`。新库直接执行完整脚本。

```sql
CREATE INDEX idx_task_jobs_reserved ON task_jobs (worker_id, status, next_execute_time);
```

在本目录运行 MySQL 8 集成测试前，准备专用空库 `scheduler_test`，设置 `SCHEDULER_TEST_URL`、`SCHEDULER_TEST_USER`、`SCHEDULER_TEST_PASSWORD`。测试会创建表，扫描库中的可领取任务，按 ID 清理本次创建的数据。

```bash
mvn -Dgroups=live -DexcludedGroups= -Dtest=TaskEngineMySqlTest test
```

已有投递记录的环境升级前，先停掉旧版执行机，将旧状态统一为待确认。新库无需执行。

```sql
UPDATE delivery_records SET status = 'PENDING' WHERE status IN ('IN_FLIGHT', 'UNKNOWN');
```

投递集成测试 `DeliveryMySqlTest` 使用本机专用空库 `delivery_test`。设置 `DELIVERY_TEST_URL`（`jdbc:mysql://127.0.0.1:端口/delivery_test`）、`DELIVERY_TEST_USER` 和 `DELIVERY_TEST_PASSWORD`，将上述命令的测试类名替换为 `DeliveryMySqlTest`。

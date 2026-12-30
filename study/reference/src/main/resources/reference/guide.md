# MiniHarness 工作助手 · 源码与知识索引

使用方法
========

在左侧新建会话，给当前项目一个独立的文件列表、长期偏好和短期历史。右侧可以打开文件、任务、记忆和动态。手机上使用左上角菜单与右上角“工作区”。

• 上传一份 UTF-8 的周报。点“问助手”，或发送“请读周报，列出下周待办，保存到 下周计划.md”。确认卡片里能看到完整内容，批准后才会生成文件。
• 发送“请记住我的周报按照结论、风险、下一步的顺序写”。检查申请里的合并结果。记忆是整段替换，也可以在记忆面板直接编辑。
• 发送“工作日早上 9 点，阅读下周计划，提醒我今天最值得跟进的一件事”。检查 Cron、指令和时间，确认后到任务页查看。也能直接点“创建任务”，支持一次、每日、工作日与六段 Spring Cron，秒位为 0。
• 定时任务不继承对话历史。明确写出文件名和希望得到的结果。执行结果送到所属会话和站内通知。没有飞书、短信或邮件推送。每次执行都可能消耗模型额度。
• 发送“请让独立审阅助手复核这份拟稿对原始目标的覆盖，列出遗漏”。展开执行记录查看 review_text。是否调用由模型决定。
• 需要新资料时勾选“本轮联网”。即使未勾选，正常对话和工具读到的文件内容也会提交给配置的模型服务。联网开关只单独授权公开网页搜索。请勿上传密钥及不适合发送给模型的资料。
• “导出会话”后台生成 UTF-8 CSV，生成后从同一会话下载。删除文件不会删除已写进历史回复的内容。整个网站是单人工作空间，所有持有登录密码的人共享数据。

从哪里开始看
============

仓库：MiniHarness
Java：study/reference/src/main/java/com/chinazhouwy/reference/
页面与建表：study/reference/src/main/resources/reference/
依赖：study/reference/pom.xml
独立构建：mvn -f study/reference/pom.xml clean package
部署打包：bash study/reference/build-reference.sh

第 1 条线：从网页到数据库
-------------------------

01  ReferenceServer.main
    Spring Boot 4.1.0 的独立启动入口。@ComponentScan 从当前包开始，飞书长连接所在的兄弟包不会被扫描。
    跟踪 SpringApplication.run → AbstractApplicationContext.refresh → finishBeanFactoryInitialization。
    看 @Bean 创建 HikariDataSource、JdbcTemplate、事务管理器、SqlSessionTemplate 和 OpenAIChatModel。
    追问：为什么不直接对主应用整体扫描？哪个对象负责关闭连接池？

02  index.html 的 api / refresh / renderRun → AssistantApi.act / state
    浏览器生成请求 ID，POST 只入队，GET 轮询查询进度和结果。关闭页面不会取消已持久化请求。
    同一个请求号和相同内容重复提交只保留一行。相同请求号配不同内容返回冲突。
    注意：重新点发送会分配新 ID。不能仅靠文本相同判断重复。

03  WorkspaceMapper.runs / files / drafts
    MyBatis 3.5.19 的 @Select 读取页面投影，#{room} 绑定查询条件。
    源码：MapperProxy.invoke → MapperMethod.execute → SqlSessionTemplate → Executor.query。
    写操作由 JdbcTemplate 执行；共用 HikariCP 连接池。页面只加载最近 100 条执行、80 条事件。
    实际数据使用磁盘 H2。这里只验证单机文件数据库，不推导 MySQL 的隔离级别或分布式性能。

第 2 条线：一个 Bot 如何处理多轮对话
-----------------------------------

04  TaskWorker.poll → WorkQueue.claim → BotAgents.execute / create
    Spring 单例 BotAgents 通过 ConcurrentHashMap.computeIfAbsent 按 CHAT、TIMER 创建两个可复用主 Agent。
    模型、工具定义和中间件共享。单次调用的 Run、Turn、RuntimeContext、待审批提案各自独立。
    DCL 双重检查锁可以解决一个延迟实例的安全发布，无法管理多个 Bot、会话顺序和审批归属。
    退出时 @PreDestroy 释放实例。不要在每次聊天的 try-with-resources 里关闭共享 Agent。

05  WorkQueue.claim 的 NOT EXISTS + ReActAgent.callSerializationKey
    同房间旧聊天仍在 READY/RUNNING 时，新请求不能抢到。其他房间和定时任务可以由其他线程执行。
    AgentScope Java 2.1.0-beta2：ReActAgent.threadKey 将 userId、journalAgentId、sessionId、threadId
    组成 ThreadKey。AgentBase.serializeOnKey 使用每个 Agent 实例自己的 callGates 组织前后 Mono。
    数据库排序保护历史读取到结果提交之间的窗口，框架只负责实例内调用。文件锁无法代替这两个边界。

06  BotAgents.execute → AssistantPolicy.onSystemPrompt
    房间的 memory 来自用户手动保存或批准的长期偏好。短期消息从已完成的 CHAT 记录恢复。
    每轮动态补充上海时间、入口、搜索权限、长期偏好和本次执行已存的计划。不会把可变 chatId 放在共享工具字段里。
    每轮结束清理框架本地缓存，避免同时维护两套历史。数据库记录是恢复依据。

07  ConversationCompactor.compactIfNeeded
    历史达到 10 轮，或字符数超过 24000 且至少有 3 轮时，尝试为较早的完整轮次生成摘要。
    最近两轮和本轮输入保留原文。框架拒绝无收益的摘要时保留原始上下文。
    摘要与游标在 WorkQueue.finish 中随回复一起提交。字符数是应用启发式阈值，不是精确的模型 Token 上限。
    入口在 BotAgents.execute，使用真实模型。没有把此步骤当作长期记忆自动提取。

08  WorkspaceTools.files / read / search / plan / propose / review
    @Tool、@ToolParam 提供函数描述。框架注入 RuntimeContext，模型不能自行确定房间或授权。
    读取文件同时检查房间和 ID。一次读取最多 12000 字符。search 复用现有 DeepSeekWebTools.webSearch。
    review 使用 Mono.using 管理一次性复核 Agent，只有文本输入，没有文件、网络和再次委派的工具。
    执行顺序是 主 Agent → review_text → 复核 Agent → 主 Agent。普通文件查询只调用 Java 方法。
    save_plan 记录复杂任务的目标和进度，重试时重新注入。没有自动语义评测器，也没有保证按任意 DAG 精确恢复。

09  AssistantPolicy.onModelCall / onActing → WorkQueue.audit
    用 run_id 关联整轮执行，用 epoch 区分重试代次。记录模型消息条数、工具名和计划，不向前端展示密钥和隐藏推理。
    字段权限先在工具入口判断。定时入口拒绝提案、联网和委派。返回 DENIED 让主循环有机会改为只读操作。
    maxIters、maxRetries 和调用超时限制消耗。提示词能引导行为，真正的写入边界在代码里。

10  WorkspaceTools.propose → WorkQueue.finish → Workspace.decide
    AtomicReference 限制一轮只生成一张申请。完成事务持久化申请，浏览器批准后才获得实际副作用。
    SELECT ... FOR UPDATE 锁定仍处于 PENDING 的申请，写文件、写记忆或创建任务与审批状态一起提交。
    拒绝后没有业务写入。重复审批会被拒绝。手工上传、直接编辑记忆及手工创建任务则由用户自己发起。
    追问：若模型在请求结束前失败，申请是否会留在数据库？为什么单靠内存 CAS 无法防御跨请求重复审批？

第 3 条线：调度、故障恢复和文件服务
------------------------------------

11  Workspace.next → WorkQueue.fireDue
    jobs 是任务定义。work 是执行实例。audit 是带执行代次的轨迹。定时器只扫描到期定义。
    在同一短事务里锁定定义、更新下次时间、插入实例。实例键是任务 ID 加原定触发毫秒。
    一次性任务到期后停用，周期任务从当前时间找下一次，停机期间遗漏的多轮合并为一次。
    暂停或删除任务不撤销已入队执行。立即执行会创建独立实例，不改变原计划。

12  TaskWorker.poll / heartbeat / shutdown
    3 个处理线程，Semaphore 抢到许可再领取工作。定时扫描、续租、站内投递使用单独的调度线程。
    数据库事务不包住模型网络请求。任务租约 45 秒，10 秒续租一次。线程池退出时限制等待时间。
    源码对照：ThreadPoolExecutor、Semaphore、AbstractQueuedSynchronizer、ThreadPoolTaskScheduler。
    租约到期不说明旧线程停止。超时和进程死亡都可能导致再次请求模型，并产生重复计费。

13  WorkQueue.claim / renew / checkpoint / finish / failure
    READY → RUNNING → DONE。符合条件的临时异常使用退避和抖动，最多自动尝试 3 次，其他失败进入 FAILED。
    条件更新检查状态、owner、epoch 和有效期；旧执行者不能提交新结果。记录失败尝试便于手动判断。
    进程重启后，READY 可直接领取，过期 RUNNING 可接管。恢复粒度是一次工作，已保存计划用于提示。
    这不是逐个模型响应和工具结果的 Durable 回放。真实外部写入还需要对方幂等键、结果查询和对账。

14  BotAgents.export → Workspace.save → AssistantApi.download
    逐行查询已完成记录，处理 CSV 引号、换行和公式前缀。输出上限 50 万字符，UTF-8 带 BOM。
    文件名只作为元数据，文件正文存在数据库。没有把模型提供的文件名拼到操作系统路径上。
    这是一套小文件服务。更大的附件需流式对象存储、分片、下载授权和清理策略。

15  WorkQueue.finish / publish
    定时和导出完成时，在同一事务中写入结果和 outbox。独立扫描用业务执行 ID 合并到 inbox 后标记发布。
    两张表目前位于同一数据库，通知渠道是站内动态。没有接入 RocketMQ，也没有端到端恰好一次承诺。
    源码对照：TransactionInterceptor.invoke → TransactionAspectSupport.invokeWithinTransaction。
    注意 WorkQueue 和 Workspace 的事务入口从其他 Bean 调用，避免同类自调用绕过代理。

延伸阅读与替换边界
==================

• Spring：在 ReferenceServer 中追踪 BeanDefinition、BFPP、BPP、@Scheduled、事务代理及销毁顺序。
• JVM：对照 TaskWorker 线程池、Reactor 回调、连接池与调用超时。需要定位积压时检查线程转储与 JFR。
• Redis / Redisson：对照数据库租约与 RLock、Watchdog、Lua 所有者校验。多级缓存只适合可失效的文件元数据，不能承担最终审批。
• RocketMQ：由 publish 扩展到真实 Broker。对比 4.x Remoting、5.x gRPC/Proxy，继续检查重平衡、顺序、死信和消费端唯一键。
• 分布式事务：将本地审批与外部写入拆开时，再评估 TCC、Saga、Seata AT。先明确未知结果与补偿依据。
• Netty / RPC：从模型客户端和 HTTP 边界学习网络超时、分帧、连接池和背压。网页是 Spring MVC，状态刷新用轮询。
• AgentScope：对照 HarnessAgent、ContextSource、MemoryFlushManager、MemoryConsolidator、TaskList、PlanMode、MCP、DurableRuntime，逐项验证后再替换。
• 企业 SDK：有第二个真实接入方再提炼 Starter、SPI、配置、Trace、指标与拦截器。这里没有独立搭建整个平台。

以上延伸条目未作为线上组件部署。当前只有个人助手、真实模型、任务执行和文件服务。未使用其他应用的 Redis、MQ、MySQL 或挂载目录。

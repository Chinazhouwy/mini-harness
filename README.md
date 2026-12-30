# MiniHarness

在自己写的飞书助手上，逐步掌握 Java 中间件、分布式系统与 AI Agent 工程。每个改动从用户遇到的问题出发，亲手实现关键逻辑，对照框架源码，复现故障，再用证据讲清方案为什么有效、什么情况下会失效。

[需求与验收](docs/REQUIREMENTS.md) · [架构与源码](docs/ARCHITECTURE.md) · [路线图与面试映射](docs/ROADMAP.md) · [进度与验证](docs/PROGRESS.md) · [SDD 协作约定](AGENTS.md)

## 要做成什么

- 用户能持续与助手协作。聊天、模拟面试、学习计划都能保留目标和约束。长对话能追溯原文，跑偏时能纠正，工具操作有权限和预算边界。
- 用户能把提醒、整理文件、导出和投递交给助手。系统能解释一次任务由谁执行、是否成功、失败后如何恢复、结果未知时如何核实。
- 开发者能从需求追到代码、测试、源码依据和故障记录。面试时能分清工作经历、个人实现、参考代码和待验证设计。

这些是建设目标。当前主应用已有飞书文本收发、ReAct、工具委派、会话状态、Markdown 记忆、单机定时和事件监控代码。当前验证范围以[进度表](docs/PROGRESS.md)为准。

## 从哪里开始

先读 [R-001](specs/001-agent-lifecycle/spec.md)。小飞同时服务两个聊天时，哪些对象可以共享，哪些数据必须随调用传入？先画出 [AiConfig](app/feishubot/src/main/java/com/chinazhouwy/feishubot/bot/AiConfig.java) 中的 Bean 与一次请求的关系，再讨论排队、复用与关闭。该需求尚未进入编码。

SDD 按需求分析 → 技术设计 → 任务拆分 → 编码 → 单元测试 → 集成与故障测试 → 代码审查 → 文档更新推进。一次只做一项可验收的改动，核心代码由学习者先写。

## 运行与范围

从仓库根目录执行 `mvn clean verify`，默认只构建 [飞书应用](app/feishubot/README.md)。启动会连接真实飞书并恢复启用中的任务，请先核对本地配置和目标会话。

| 位置 | 用途 |
|---|---|
| [app/feishubot](app/feishubot) | 唯一主应用，按职责分 Java 子包 |
| [study/reference](study/reference/README.md) | [可交互的网页助手](https://zhouwy.top/miniharness/)，独立构建，供对照学习 |
| [study/studio](study/studio/README.md) | 旧版 Vue 工作台，仅保留前端 |
| [study](study) 其余目录 | 旧 core、runtime、spring-ai 及三个框架学习模块，使用 `-Pstudy` 选择。参考助手与 Studio 单独构建 |

docs 中的 v0.1 方案、旧交接记录和框架对比保留为历史材料。当前迭代以上方 SDD 文档为准。

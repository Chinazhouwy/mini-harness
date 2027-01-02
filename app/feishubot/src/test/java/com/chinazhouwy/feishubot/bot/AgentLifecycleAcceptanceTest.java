package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.messaging.FeishuSender;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.persistence.SqliteAgentStateStore;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.chinazhouwy.feishubot.schedule.BotTaskScheduler;
import com.chinazhouwy.feishubot.schedule.SchedTask;
import com.chinazhouwy.feishubot.schedule.ScheduleTaskTool;
import com.chinazhouwy.feishubot.tool.DeepSeekWebTools;
import com.chinazhouwy.feishubot.tool.FeishuTools;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import com.chinazhouwy.feishubot.tool.ServerSandboxTools;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * R-001（A1–A6）与并发门控全链路离线验收测试。
 * 全程走真实 AgentScope 2.1 ReActAgent + Middleware + SqliteAgentStateStore，仅替换 Model 与 FeishuSender。
 */
class AgentLifecycleAcceptanceTest {

    @TempDir
    Path tempDir;

    private record SentMessage(String chatId, String text) {}

    private record RecordedCall(List<Msg> messages, List<String> toolNames) {
        String systemText() {
            return messages.stream()
                    .filter(m -> m.getRole() == MsgRole.SYSTEM)
                    .map(Msg::getTextContent)
                    .reduce("", (a, b) -> a + "\n" + b);
        }

        String allText() {
            return messages.stream()
                    .map(m -> m.getRole() + ":" + String.valueOf(m.getTextContent()))
                    .reduce("", (a, b) -> a + "\n" + b);
        }
    }

    @FunctionalInterface
    private interface CallHandler {
        Flux<ChatResponse> handle(List<Msg> messages, List<ToolSchema> tools);
    }

    private static final class StubModel implements Model {
        private final CopyOnWriteArrayList<RecordedCall> calls = new CopyOnWriteArrayList<>();
        private volatile CallHandler handler;
        private String modelName = "stub-model";

        StubModel(CallHandler handler) {
            this.handler = handler;
        }

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            List<String> names = tools == null ? List.of() : tools.stream().map(ToolSchema::getName).sorted().toList();
            calls.add(new RecordedCall(List.copyOf(messages), names));
            return handler.handle(messages, tools);
        }

        @Override
        public String getModelName() {
            return modelName;
        }
    }

    private static Flux<ChatResponse> textResponse(String text) {
        return Flux.just(ChatResponse.builder()
                .id("resp-" + UUID.randomUUID())
                .content(List.of(TextBlock.builder().text(text).build()))
                .finishReason("stop")
                .build());
    }

    private static Flux<ChatResponse> toolCallResponse(String callId, String toolName, Map<String, Object> args) {
        return Flux.just(ChatResponse.builder()
                .id("resp-" + UUID.randomUUID())
                .content(List.of(new ToolUseBlock(callId, toolName, args)))
                .finishReason("tool_calls")
                .build());
    }

    private record HarnessEnv(
            SqliteDatabase db,
            SqliteAgentStateStore stateStore,
            AgentWorkspace workspace,
            AgentEventStore eventStore,
            BotTaskScheduler scheduler,
            SessionTurnCoordinator coordinator,
            AgentFactory factory,
            AiReplyService replyService,
            CopyOnWriteArrayList<SentMessage> sent) implements AutoCloseable {
        @Override
        public void close() {
            replyService.close();
            factory.close();
            coordinator.close();
            scheduler.close();
            eventStore.close();
            db.close();
        }
    }

    private HarnessEnv newEnv(Model model, Path legacyStateDir, int maxPending, Duration timeout) {
        SqliteDatabase db = new SqliteDatabase(tempDir.resolve("db-" + UUID.randomUUID() + ".sqlite"));
        SqliteAgentStateStore stateStore = new SqliteAgentStateStore(db, legacyStateDir);
        AgentWorkspace workspace = new AgentWorkspace(tempDir.resolve("evolution-" + UUID.randomUUID()));
        AgentEventStore eventStore = new AgentEventStore(db, 14);
        BotTaskScheduler scheduler = new BotTaskScheduler(db, null);
        ScheduleTaskTool scheduleTool = new ScheduleTaskTool(scheduler);
        QuantResearchTool quantTool = new QuantResearchTool((id, idea) ->
                new QuantResearchTool.BacktestOutcome.Success(id, "512890", "trend", "2023~2026", "+28%", "-8%", "12元", "+20%", "ok"));
        ServerSandboxTools sandboxTools = new ServerSandboxTools("", "");
        FeishuTools feishuTools = new FeishuTools(tempDir.resolve("home-" + UUID.randomUUID()));
        AgentFactory factory = new AgentFactory(model, stateStore, feishuTools, new DeepSeekWebTools(""),
                scheduleTool, quantTool, sandboxTools, eventStore, workspace);
        SessionTurnCoordinator coordinator = new SessionTurnCoordinator(maxPending, timeout);
        CopyOnWriteArrayList<SentMessage> sent = new CopyOnWriteArrayList<>();
        FeishuSender sender = new FeishuSender((chatId, text) -> sent.add(new SentMessage(chatId, text)));
        AiReplyService replyService = new AiReplyService(factory, new BotRegistry(), eventStore,
                scheduler, sender, null, coordinator);
        return new HarnessEnv(db, stateStore, workspace, eventStore, scheduler, coordinator, factory, replyService, sent);
    }

    private static void writeUserMarker(AgentWorkspace workspace, String botId, String chatId, String marker) throws Exception {
        Path file = workspace.profileDir(botId, chatId).resolve("USER.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "MARKER=" + marker + "\n");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "longTurn", matches = "true")
    void activeResearchCanCrossTwoMinutesWithoutRepeatingTools() {
        AtomicInteger calls = new AtomicInteger();
        StubModel model = new StubModel((messages, tools) -> calls.incrementAndGet() == 1
                ? toolCallResponse("probe", "list_tools", Map.of()).delaySubscription(Duration.ofSeconds(104))
                : textResponse("已完成").delaySubscription(Duration.ofSeconds(20)));
        try (HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10))) {
            var service = env.replyService();
            assertThat(service.reply("chat_long", "研究", service.newContext("chat_long", "long-1")))
                    .contains("已完成");
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    @Test
    void chatCompletesPastTenToolRoundsWhileScheduledAgentKeepsItsLimit() {
        AtomicInteger count = new AtomicInteger();
        StubModel model = new StubModel((messages, tools) -> count.incrementAndGet() <= 15
                ? toolCallResponse("step-" + count.get(), "list_tools", Map.of()) : textResponse("研究完成"));
        try (HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10))) {
            var service = env.replyService();
            String answer = service.reply("chat_a", "探索", service.newContext("chat_a", "m-1"));
            assertThat(answer).contains("研究完成").doesNotContain("轮上限");
            assertThat(count.get()).isEqualTo(16);
            assertThat(env.factory().agentFor(new Bot("main", "main"), AgentFactory.EntryKind.SCHEDULED)
                    .getMaxIters()).isEqualTo(10);
            assertThat(service.reply("chat_a", "下一轮", service.newContext("chat_a", "m-2")))
                    .doesNotContain("轮上限");
        }
    }

    @Test
    void a1_concurrentChatsIsolatePromptsAndScheduleTargets() throws Exception {
        CyclicBarrier bothInModel = new CyclicBarrier(2);
        AtomicInteger callSeq = new AtomicInteger();
        StubModel model = new StubModel((messages, tools) -> {
            boolean hasToolResult = messages.stream().anyMatch(m -> m.getRole() == MsgRole.TOOL);
            String sys = messages.stream().filter(m -> m.getRole() == MsgRole.SYSTEM)
                    .map(Msg::getTextContent).reduce("", (a, b) -> a + b);
            if (!hasToolResult) {
                try {
                    bothInModel.await(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    return Flux.error(e);
                }
                String tag = sys.contains("MARKER=ALPHA") ? "ALPHA" : "BETA";
                return toolCallResponse("call-" + callSeq.incrementAndGet(), "schedule_task",
                        Map.of("cron", "0 0 9 * * *", "instruction", "remind-" + tag));
            }
            return textResponse(sys.contains("MARKER=ALPHA") ? "done-ALPHA" : "done-BETA");
        });

        try (HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10));
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            writeUserMarker(env.workspace(), "main", "chat_alpha", "ALPHA");
            writeUserMarker(env.workspace(), "main", "chat_beta", "BETA");

            Future<String> fa = exec.submit(() -> {
                RuntimeContext ctx = env.replyService().newContext("chat_alpha", "m-a");
                return env.replyService().reply("chat_alpha", "帮我设个提醒", ctx);
            });
            Future<String> fb = exec.submit(() -> {
                RuntimeContext ctx = env.replyService().newContext("chat_beta", "m-b");
                return env.replyService().reply("chat_beta", "也帮我设个提醒", ctx);
            });

            assertThat(fa.get(10, TimeUnit.SECONDS)).contains("done-ALPHA");
            assertThat(fb.get(10, TimeUnit.SECONDS)).contains("done-BETA");
            // 验证同一复用 CHAT Agent 并发服务两会话：只创建了 1 个 Agent 实例。
            assertThat(env.factory().createdCount()).isEqualTo(1);
            // 验证两个会话的模型系统提示词均未串味。
            assertThat(model.calls).allSatisfy(c -> {
                String sys = c.systemText();
                assertThat(sys.contains("MARKER=ALPHA") && sys.contains("MARKER=BETA")).isFalse();
            });
            // 验证并发调用无状态 schedule_task 写入的 chatId 与发起方严格一致。
            List<SchedTask> tasks = env.scheduler().list();
            assertThat(tasks).hasSize(2);
            assertThat(tasks).anySatisfy(t -> {
                assertThat(t.chatId()).isEqualTo("chat_alpha");
                assertThat(t.instruction()).isEqualTo("remind-ALPHA");
            });
            assertThat(tasks).anySatisfy(t -> {
                assertThat(t.chatId()).isEqualTo("chat_beta");
                assertThat(t.instruction()).isEqualTo("remind-BETA");
            });
        }
    }

    @Test
    void a2_sameChatQueuesSecondTurnUntilFirstPersists() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger turnNo = new AtomicInteger();

        StubModel model = new StubModel((messages, tools) -> {
            int n = turnNo.incrementAndGet();
            if (n == 1) {
                firstEntered.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Flux.error(e);
                }
                return textResponse("FIRST_CONCLUSION_XYZ");
            }
            return textResponse("SECOND_EXPANDED");
        });

        try (HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10));
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> f1 = exec.submit(() -> {
                RuntimeContext ctx = env.replyService().newContext("chat_same", "m-1");
                return env.replyService().reply("chat_same", "整理周报", ctx);
            });
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<String> f2 = exec.submit(() -> {
                RuntimeContext ctx = env.replyService().newContext("chat_same", "m-2");
                return env.replyService().reply("chat_same", "把第二条展开", ctx);
            });
            // 给第二轮充分时间进入门控等待，确认此时模型只收到第一轮。
            Thread.sleep(150);
            assertThat(turnNo.get()).isEqualTo(1);
            assertThat(env.coordinator().isRunning("main:chat_same")).isTrue();

            releaseFirst.countDown();
            assertThat(f1.get(10, TimeUnit.SECONDS)).contains("FIRST_CONCLUSION_XYZ");
            assertThat(f2.get(10, TimeUnit.SECONDS)).contains("SECOND_EXPANDED");
            assertThat(model.calls).hasSize(2);
            // 第二轮请求必须能看到第一轮回复，证明先落盘再放行。
            assertThat(model.calls.get(1).allText()).contains("FIRST_CONCLUSION_XYZ");
            // 验证持久化到 SQLite 的 AgentState 包含两轮完整消息。
            AgentState stored = env.stateStore().get("feishu-user", "main:chat_same", "agent_state", AgentState.class).orElseThrow();
            assertThat(stored.getContext().stream().map(Msg::getTextContent).toList())
                    .anyMatch(s -> s != null && s.contains("FIRST_CONCLUSION_XYZ"))
                    .anyMatch(s -> s != null && s.contains("SECOND_EXPANDED"));
        }
    }

    @Test
    void a3_profileUpdateBetweenTurnsTakesEffectWithoutRebuildingAgent() throws Exception {
        StubModel model = new StubModel((messages, tools) -> textResponse("ok"));
        try (HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10))) {
            writeUserMarker(env.workspace(), "main", "chat_a", "V1_PREF");
            writeUserMarker(env.workspace(), "main", "chat_b", "B_ONLY");

            env.replyService().reply("chat_a", "你好", env.replyService().newContext("chat_a", "m-1"));
            writeUserMarker(env.workspace(), "main", "chat_a", "V2_PREF_UPDATED");
            env.replyService().reply("chat_a", "再问一次", env.replyService().newContext("chat_a", "m-2"));
            env.replyService().reply("chat_b", "乙的问题", env.replyService().newContext("chat_b", "m-3"));

            assertThat(env.factory().createdCount()).isEqualTo(1);
            assertThat(model.calls.get(0).systemText()).contains("V1_PREF").doesNotContain("V2_PREF_UPDATED");
            assertThat(model.calls.get(1).systemText()).contains("V2_PREF_UPDATED").doesNotContain("V1_PREF");
            assertThat(model.calls.get(2).systemText()).contains("B_ONLY").doesNotContain("V2_PREF_UPDATED");
        }
    }

    @Test
    void a4_scheduledEntryHidesScheduleToolsAndIsolatesHistory() throws Exception {
        AtomicInteger step = new AtomicInteger();
        StubModel model = new StubModel((messages, tools) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return toolCallResponse("call-sched", "schedule_task",
                        Map.of("cron", "0 0 9 * * *", "instruction", "每日复盘"));
            }
            if (s == 2) {
                return textResponse("已创建定时任务");
            }
            return textResponse("定时复盘结果");
        });

        try (HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10))) {
            writeUserMarker(env.workspace(), "main", "chat_owner", "OWNER_PREF");
            env.replyService().reply("chat_owner", "每天九点提醒我复盘",
                    env.replyService().newContext("chat_owner", "m-1"));
            List<SchedTask> tasks = env.scheduler().list();
            assertThat(tasks).hasSize(1);
            SchedTask task = tasks.getFirst();

            // 聊天入口应暴露 schedule_task / stop_task / quant_backtest / 服务器感知、离线沙箱与受信任落库工具。
            assertThat(model.calls.get(0).toolNames()).contains(
                    "web_search", "web_fetch",
                    "schedule_task", "stop_task", "list_tasks",
                    "quant_backtest", "quant_strategies", "quant_study",
                    "server_status", "quant_data_catalog", "quant_python_sandbox", "quant_save_research");

            // 触发定时执行。
            env.replyService().runScheduled(task);
            RecordedCall scheduledCall = model.calls.getLast();
            // 定时入口禁止暴露 schedule_task、stop_task、quant_backtest 与服务器/沙箱/落库工具。
            assertThat(scheduledCall.toolNames()).doesNotContain(
                    "schedule_task", "stop_task", "list_tasks",
                    "quant_backtest", "quant_strategies", "quant_study",
                    "server_status", "quant_data_catalog", "quant_python_sandbox", "quant_save_research");
            assertThat(scheduledCall.systemText()).contains("OWNER_PREF");
            // 定时执行历史按任务隔离，且结果准确投递回 chat_owner。
            assertThat(env.stateStore().exists("feishu-user", "main:task:" + task.taskId())).isTrue();
            assertThat(env.sent()).hasSize(1);
            assertThat(env.sent().getFirst().chatId()).isEqualTo("chat_owner");
            assertThat(env.sent().getFirst().text()).startsWith("模型 · stub-model\n──────────\n定时复盘结果");
        }
    }

    @Test
    void a5_modelFailureRecoversAndShutdownClosesEachAgentOnce() {
        AtomicInteger attempt = new AtomicInteger();
        StubModel model = new StubModel((messages, tools) -> {
            if (attempt.incrementAndGet() == 1) {
                return Flux.error(new RuntimeException("upstream 503"));
            }
            return textResponse("RECOVERED_OK");
        });

        HarnessEnv env = newEnv(model, null, 4, Duration.ofSeconds(10));
        try {
            assertThatThrownBy(() -> env.replyService().reply("chat_err", "第一轮",
                    env.replyService().newContext("chat_err", "m-1")))
                    .hasMessageContaining("upstream 503");
            // 失败后门控租约已释放，第二轮可正常完成。
            String second = env.replyService().reply("chat_err", "第二轮",
                    env.replyService().newContext("chat_err", "m-2"));
            assertThat(second).contains("RECOVERED_OK");
            assertThat(env.factory().createdCount()).isEqualTo(1);
            assertThat(env.factory().closedCount()).isZero();
        } finally {
            env.close();
        }
        // 容器关闭后每个实例只关闭一次，再次调用 close() 幂等。
        assertThat(env.factory().closedCount()).isEqualTo(env.factory().createdCount());
        env.factory().close();
        assertThat(env.factory().closedCount()).isEqualTo(env.factory().createdCount());
    }

    @Test
    void a6_migratesLegacyJsonStateIntoSqliteWithoutCrossSessionLeak() {
        Path legacyDir = tempDir.resolve("legacy-json-state");
        JsonFileAgentStateStore legacy = new JsonFileAgentStateStore(legacyDir);
        AgentState oldState = AgentState.builder()
                .sessionId("main:chat_legacy")
                .userId("feishu-user")
                .context(List.of(
                        new UserMessage("老历史问题"),
                        AssistantMessage.builder().content(List.of(TextBlock.builder().text("LEGACY_FACT_9527").build())).build()))
                .build();
        legacy.save("feishu-user", "main:chat_legacy", "agent_state", oldState);

        StubModel model = new StubModel((messages, tools) -> textResponse("NEW_TURN_ANSWER"));
        try (HarnessEnv env = newEnv(model, legacyDir, 4, Duration.ofSeconds(10))) {
            String reply = env.replyService().reply("chat_legacy", "继续老话题",
                    env.replyService().newContext("chat_legacy", "m-1"));
            assertThat(reply).contains("NEW_TURN_ANSWER");
            assertThat(model.calls.get(0).allText()).contains("LEGACY_FACT_9527");
            // 验证另一个新会话未混入老会话历史。
            env.replyService().reply("chat_other", "新话题",
                    env.replyService().newContext("chat_other", "m-2"));
            assertThat(model.calls.get(1).allText()).doesNotContain("LEGACY_FACT_9527");
            assertThat(env.stateStore().getVersioned("feishu-user", "main:chat_legacy", "agent_state", AgentState.class).version())
                    .isGreaterThanOrEqualTo(1L);
        }
    }

    @Test
    void queueLimitAndTimeoutProtectAgainstSlowModelPileup() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubModel model = new StubModel((messages, tools) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return textResponse("slow-ok");
        });

        // maxPending=2（1 个在执行 + 1 个排队），等待超时 200ms。
        try (HarnessEnv env = newEnv(model, null, 2, Duration.ofMillis(200));
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> f1 = exec.submit(() ->
                    env.replyService().reply("chat_busy", "m1", env.replyService().newContext("chat_busy", "1")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<String> f2 = exec.submit(() ->
                    env.replyService().reply("chat_busy", "m2", env.replyService().newContext("chat_busy", "2")));
            Thread.sleep(40);
            // 第 3 条超过排队上限，立即收到忙碌提示，不调模型。
            String f3 = env.replyService().reply("chat_busy", "m3", env.replyService().newContext("chat_busy", "3"));
            assertThat(f3).contains("正在排队处理");

            // 第 2 条等待超过 200ms 后超时返回。
            assertThat(f2.get(5, TimeUnit.SECONDS)).contains("排队等待超时");
            release.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS)).contains("slow-ok");
            assertThat(model.calls).hasSize(1);
        }
    }

    @Test
    void toolResultEvictionOffloadsOversizedToolOutputToWorkspace() throws Exception {
        AtomicInteger turn = new AtomicInteger();
        String hugeSummary = "DATA_LINE_".repeat(2_200); // > 20,000 chars (> 16,000 eviction threshold)
        StubModel model = new StubModel((messages, tools) -> {
            if (turn.incrementAndGet() == 1) {
                return toolCallResponse("call-huge", "quant_backtest", Map.of("idea", "红利低波512890趋势"));
            }
            return textResponse("evicted-handled");
        });

        Path home = tempDir.resolve("evict-home");
        SqliteDatabase db = new SqliteDatabase(tempDir.resolve("evict.db"));
        SqliteAgentStateStore stateStore = new SqliteAgentStateStore(db, (Path) null);
        AgentWorkspace workspace = new AgentWorkspace(tempDir.resolve("evict-ws"));
        AgentEventStore eventStore = new AgentEventStore(db, 14);
        BotTaskScheduler scheduler = new BotTaskScheduler(db, null);
        ScheduleTaskTool scheduleTool = new ScheduleTaskTool(scheduler);
        QuantResearchTool hugeQuantTool = new QuantResearchTool((id, idea) ->
                new QuantResearchTool.BacktestOutcome.Success(id, "512890", "trend", "2023~2026", "+20%", "-5%", "10元", "+15%", hugeSummary));
        FeishuTools feishuTools = new FeishuTools(home);
        AgentFactory factory = new AgentFactory(model, stateStore, feishuTools, new DeepSeekWebTools(""),
                scheduleTool, hugeQuantTool, eventStore, workspace);
        SessionTurnCoordinator coordinator = new SessionTurnCoordinator(4, Duration.ofSeconds(10));
        FeishuSender sender = new FeishuSender((c, t) -> {});
        AiReplyService replyService = new AiReplyService(factory, new BotRegistry(), eventStore,
                scheduler, sender, null, coordinator);
        try {
            String reply = replyService.reply("chat_evict", "跑个大结果回测",
                    replyService.newContext("chat_evict", "m-evict"));
            assertThat(reply).contains("evicted-handled");
            // 第二次送给模型的工具结果已被截断卸载，而非 22KB 原文直接撑爆上下文。
            String secondCallText = model.calls.get(1).allText();
            assertThat(secondCallText.length()).isLessThan(10_000);
            Path evictedDir = home.resolve(".feishu-agent-workspace/.evicted-tool-results");
            assertThat(Files.isDirectory(evictedDir)).isTrue();
            try (var walked = Files.walk(evictedDir)) {
                assertThat(walked.filter(Files::isRegularFile).count()).isGreaterThanOrEqualTo(1L);
            }
        } finally {
            replyService.close();
            factory.close();
            coordinator.close();
            scheduler.close();
            eventStore.close();
            db.close();
        }
    }

    @Test
    void backupContinuesAfterToolAndNextTurnStartsOnPrimary() throws Exception {
        var primary = new StubModel((messages, tools) -> Flux.error(new java.util.concurrent.TimeoutException()));
        var step = new AtomicInteger();
        var backup = new StubModel((messages, tools) -> step.incrementAndGet() == 1
                ? toolCallResponse("fallback-schedule", "schedule_task",
                    Map.of("cron", "0 0 9 * * *", "instruction", "模拟复盘"))
                : textResponse("已处理"));
        backup.modelName = "kimi-k3.1-pro";
        var model = new TaskModel(com.chinazhouwy.feishubot.config.ModelConfig.Task.CHAT,
                primary, backup, Duration.ofSeconds(2));
        try (var env = newEnv(model, null, 4, Duration.ofSeconds(10))) {
            var service = env.replyService();
            var context = service.newContext("chat_owner", "test1");
            var answer = service.reply("chat_owner", "九点复盘", context);
            assertThat(answer).doesNotContain("模型 ·");
            assertThat(ReplyModelMiddleware.format(context, answer))
                    .isEqualTo("模型 · OpenCode Go · Kimi K3.1 Pro\n──────────\n已处理");
            assertThat(env.scheduler().list()).hasSize(1);
            assertThat(primary.calls).hasSize(1);
            assertThat(backup.calls).hasSize(2);
            service.reply("chat_owner", "收到", service.newContext("chat_owner", "test2"));
            assertThat(primary.calls).hasSize(2);
            assertThat(env.scheduler().list()).hasSize(1);
        }
    }
}

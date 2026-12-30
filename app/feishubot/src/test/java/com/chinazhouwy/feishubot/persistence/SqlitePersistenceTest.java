package com.chinazhouwy.feishubot.persistence;

import com.chinazhouwy.feishubot.bot.AgentWorkspace;
import com.chinazhouwy.feishubot.bot.MemoryEvolution;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.schedule.BotTaskScheduler;
import com.chinazhouwy.feishubot.schedule.SchedTask;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.VersionedState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** SQLite WAL 持久化层专项测试：乐观锁 CAS、虚拟线程并发读写、异步批量事件与旧数据迁移。 */
class SqlitePersistenceTest {

    @TempDir
    Path tempDir;

    @Test
    void stateStoreEnforcesOptimisticConcurrencyCas() {
        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("cas.db"))) {
            SqliteAgentStateStore store = new SqliteAgentStateStore(db, (Path) null);
            assertThat(store.supportsVersioning()).isTrue();

            VersionedState<AgentState> empty = store.getVersioned("u1", "s1", "agent_state", AgentState.class);
            assertThat(empty.isPresent()).isFalse();
            assertThat(empty.version()).isEqualTo(0L);

            AgentState v1State = AgentState.builder().sessionId("s1").userId("u1")
                    .context(List.of(new UserMessage("turn-1"))).build();
            assertThat(store.saveIfVersion("u1", "s1", "agent_state", v1State, 0L)).isEqualTo(1L);
            // 重复使用 version=0 创建应当冲突返回 UNVERSIONED(-1)。
            assertThat(store.saveIfVersion("u1", "s1", "agent_state", v1State, 0L)).isEqualTo(AgentStateStore.UNVERSIONED);

            AgentState v2State = AgentState.builder().sessionId("s1").userId("u1")
                    .context(List.of(new UserMessage("turn-1"), new UserMessage("turn-2"))).build();
            assertThat(store.saveIfVersion("u1", "s1", "agent_state", v2State, 1L)).isEqualTo(2L);
            // 过期版本 1 再次写入应被拒绝。
            assertThat(store.saveIfVersion("u1", "s1", "agent_state", v1State, 1L)).isEqualTo(AgentStateStore.UNVERSIONED);

            VersionedState<AgentState> loaded = store.getVersioned("u1", "s1", "agent_state", AgentState.class);
            assertThat(loaded.version()).isEqualTo(2L);
            assertThat(loaded.value().getContext()).hasSize(2);
        }
    }

    @Test
    void sqliteWalHandlesConcurrentVirtualThreadReadsAndWritesWithoutBusyErrors() throws Exception {
        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("wal-stress.db"));
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            SqliteAgentStateStore store = new SqliteAgentStateStore(db, (Path) null);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                int idx = i;
                futures.add(exec.submit(() -> {
                    String sid = "main:chat_" + idx;
                    for (int round = 0; round < 10; round++) {
                        AgentState state = AgentState.builder().sessionId(sid).userId("u")
                                .context(List.of(new UserMessage("r-" + round))).build();
                        store.save("u", sid, "agent_state", state);
                        assertThat(store.get("u", sid, "agent_state", AgentState.class)).isPresent();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
            assertThat(store.listSessionIds("u")).hasSize(16);
        }
    }

    @Test
    void eventStoreBatchesQueriesByIndexAndPrunesRetention() {
        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("events.db"));
             AgentEventStore store = new AgentEventStore(db, 14)) {
            RuntimeContext ctx1 = store.newContext("main:c1", "msg-1");
            RuntimeContext ctx2 = store.newContext("main:c2", "msg-2");
            store.appEvent(ctx1, "MESSAGE_RECEIVED", "START", "feishu", "hello Bearer sk-secret123456");
            store.appEvent(ctx1, "AGENT_REPLY", "OK", "小飞", "world");
            store.appEvent(ctx2, "MESSAGE_RECEIVED", "START", "feishu", "other");
            store.flush();

            String trace1 = ctx1.get("feishu.traceId");
            var traceEvents = store.byTraceId(trace1);
            assertThat(traceEvents).hasSize(2);
            // 验证密钥已自动脱敏。
            assertThat(String.valueOf(traceEvents.get(0).get("summary"))).doesNotContain("sk-secret123456");
            assertThat(store.bySessionId("main:c2")).hasSize(1);
            assertThat(store.recent(2)).hasSize(2);

            int pruned = store.pruneBefore(System.currentTimeMillis() + 10_000);
            assertThat(pruned).isEqualTo(3);
            assertThat(store.recent(10)).isEmpty();
        }
    }

    @Test
    void schedulerMigratesLegacyJsonAndPersistsStopAcrossRestart() throws Exception {
        Path dbPath = tempDir.resolve("sched.db");
        Path legacyJson = tempDir.resolve("scheduled-tasks.json");
        Files.writeString(legacyJson, """
                [{"taskId":"legacy-1","botId":"main","cron":"0 0 9 * * *","zoneId":"Asia/Shanghai","instruction":"早报","chatId":"c1","enabled":true}]
                """);

        try (SqliteDatabase db = new SqliteDatabase(dbPath);
             BotTaskScheduler scheduler = new BotTaskScheduler(db, legacyJson)) {
            scheduler.restore(task -> {});
            assertThat(scheduler.list()).extracting(SchedTask::taskId).containsExactly("legacy-1");
            assertThat(scheduler.stop("legacy-1")).isTrue();
            assertThat(scheduler.list()).isEmpty();
        }
        // 重启后已停用任务不再恢复。
        try (SqliteDatabase db = new SqliteDatabase(dbPath);
             BotTaskScheduler reopened = new BotTaskScheduler(db, legacyJson)) {
            reopened.restore(task -> {});
            assertThat(reopened.list()).isEmpty();
        }
    }

    @Test
    void memoryEvolutionStoresQueueInSqliteAndUpdatesMarkdownProfile() throws Exception {
        Model fakeEvolutionModel = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<io.agentscope.core.message.Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("{\"USER.md\":\"偏好简洁结论\"}").build()))
                        .build());
            }
            @Override
            public String getModelName() { return "fake-evo"; }
        };

        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("evo.db"));
             AgentEventStore eventStore = new AgentEventStore(db, 14)) {
            AgentWorkspace workspace = new AgentWorkspace(tempDir.resolve("ws"));
            MemoryEvolution evo = new MemoryEvolution(workspace, eventStore, db, fakeEvolutionModel);
            evo.record("main", "chat_evo", "trace001", "以后回复简洁一点", "好的");
            // cutoff 设在未来 1 分钟，确保刚记录的会话满足空闲窗口。
            var method = MemoryEvolution.class.getDeclaredMethod("processPending", Instant.class);
            method.setAccessible(true);
            method.invoke(evo, Instant.now().plusSeconds(60));

            assertThat(workspace.systemPrompt("main", "chat_evo")).contains("偏好简洁结论");
            int remaining = db.read(conn -> {
                try (var ps = conn.prepareStatement("SELECT COUNT(*) FROM memory_evolution_queue");
                     var rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : -1;
                }
            });
            assertThat(remaining).isZero();
        }
    }
}

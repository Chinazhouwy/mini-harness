package com.chinazhouwy.feishubot.monitor;

import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.ExecutionIdentity;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.SubagentExposedEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolProgressEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.util.JsonUtils;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 基于 SQLite WAL + 异步批量落盘的事件存储与实时总线。
 *
 * <p>性能优化要点：
 * <ul>
 *   <li>高频流式分片事件（Text/Thinking/ToolCall Delta）仅发往内存 SSE 总线，不写磁盘，避免单次回复触发数百次 I/O。</li>
 *   <li>结构化事件通过有界队列在后台单事务批量写入（每批最多 64 条或 200ms 刷盘），消除主链路阻塞。</li>
 *   <li>查询全部走 SQLite 索引（trace_id / session_id / ts_epoch_ms），替代全量扫描 JSONL 文件，并支持按保留天数自动裁剪。</li>
 * </ul>
 */
@Component
public class AgentEventStore implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AgentEventStore.class);
    private static final int MAX_SUMMARY = 300;
    private static final int MAX_DETAIL = 4_000;
    private static final int QUEUE_CAPACITY = 4_096;
    private static final int BATCH_SIZE = 64;
    private static final long FLUSH_POLL_MS = 200L;

    private final SqliteDatabase db;
    private final int retentionDays;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Sinks.Many<Map<String, Object>> sink = Sinks.many().multicast().onBackpressureBuffer(512, false);
    private final ConcurrentHashMap<String, CallStats> modelCalls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CallStats> toolCalls = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<EventRow> writeQueue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicLong droppedCount = new AtomicLong();
    private final Thread writerThread;

    @Autowired
    public AgentEventStore(
            SqliteDatabase db,
            @Value("${feishu.monitor.retention-days:14}") int retentionDays) {
        this.db = db;
        this.retentionDays = Math.max(1, retentionDays);
        this.writerThread = Thread.ofPlatform()
                .daemon(true)
                .name("feishu-event-writer")
                .start(this::writerLoop);
    }

    /** 每次飞书消息生成一个 traceId，放进 RuntimeContext 贯穿主/子 Agent。 */
    public RuntimeContext newContext(String sessionId, String messageId) {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        return RuntimeContext.builder()
                .userId("feishu-user")
                .sessionId(sessionId)
                .put("feishu.traceId", traceId)
                .put("feishu.messageId", messageId == null ? "-" : messageId)
                .build();
    }

    /** 应用边界事件：收到消息、排队、生成回复、发送完成、处理失败。 */
    public void appEvent(RuntimeContext context, String type, String status, String name, String summary) {
        append(base(context, type, status, name, null, summary), true);
    }

    /** AgentScope 运行事件：直接消费 streamEvents() 发出的事件。 */
    public void agentEvent(RuntimeContext context, AgentEvent event) {
        String type = event.getType().name();
        Map<String, Object> metadata = event.getMetadata();
        boolean forwardedSubagent = metadata != null && metadata.containsKey("subagent_event");
        if (forwardedSubagent) type = "SUBAGENT_EVENT";

        Map<String, Object> e = base(context, type, status(event), eventName(event),
                toolCallId(event), summary(event));
        e.put("eventId", event.getId());
        e.put("ts", event.getCreatedAt() == null ? LocalDateTime.now().toString() : String.valueOf(event.getCreatedAt()));
        e.put("source", event.getSource());
        String replyId = replyId(event);
        if (replyId != null) e.put("replyId", replyId);
        if (forwardedSubagent && context != null) {
            e.put("parentSessionId", context.getSessionId());
        }

        ExecutionIdentity identity = event.getExecution();
        if (identity != null) {
            if (identity.sessionId() != null) e.put("sessionId", identity.sessionId());
            if (identity.runId() != null) e.put("runId", identity.runId());
            if (identity.turnId() != null) e.put("turnId", identity.turnId());
        }

        if (metadata != null) {
            for (String key : new String[]{"parentSessionId", "parentRunId", "parentTurnId"}) {
                Object value = metadata.get(key);
                if (value != null) e.put(key, String.valueOf(value));
            }
            Object subEvent = metadata.get("subagent_event");
            if (subEvent != null) {
                e.put("eventType", "SUBAGENT_EVENT");
                e.put("subagentEvent", String.valueOf(subEvent));
            }
            Object subName = metadata.get("subagent_name");
            if (subName != null) e.put("subagentName", String.valueOf(subName));
            Object subId = metadata.get("subagent_id");
            if (subId != null) e.put("subagentId", String.valueOf(subId));
            Object subSession = metadata.get("subagent_session_id");
            if (subSession != null) {
                String child = String.valueOf(subSession);
                e.put("subagentSessionId", child);
                e.put("parentSessionId", context == null ? "-" : context.getSessionId());
                e.put("sessionId", child);
            }
        }
        boolean persist = !isHighFrequencyDelta(event);
        append(e, persist);
    }

    /** 同步刷盘：用于查询强一致、测试断言与优雅停机。 */
    public void flush() {
        List<EventRow> batch = new ArrayList<>();
        writeQueue.drainTo(batch);
        if (!batch.isEmpty()) {
            persistBatch(batch);
        }
    }

    public long droppedEvents() {
        return droppedCount.get();
    }

    /** 查询某次飞书消息对应的事件链（走 idx_agent_events_trace 索引）。 */
    public List<Map<String, Object>> byTraceId(String traceId) {
        flush();
        return db.read(conn -> {
            List<Map<String, Object>> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT payload_json FROM agent_events WHERE trace_id = ? ORDER BY id ASC")) {
                ps.setString(1, traceId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(parsePayload(rs.getString(1)));
                }
            }
            return rows;
        });
    }

    /** 后台记忆整理只读取指定 trace 的已完成工具结果。 */
    public List<ToolOutcome> toolOutcomes(Set<String> traceIds) {
        if (traceIds == null || traceIds.isEmpty()) return List.of();
        flush();
        String placeholders = String.join(",", Collections.nCopies(traceIds.size(), "?"));
        String sql = "SELECT trace_id, name, status, summary FROM agent_events " +
                "WHERE trace_id IN (" + placeholders + ") " +
                "AND event_type = 'TOOL_CALL_DETAIL' AND status <> 'START' ORDER BY id ASC";
        return db.read(conn -> {
            List<ToolOutcome> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int idx = 1;
                for (String id : traceIds) ps.setString(idx++, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new ToolOutcome(str(rs.getString(1)), str(rs.getString(2)),
                                str(rs.getString(3)), str(rs.getString(4))));
                    }
                }
            }
            return out;
        });
    }

    public record ToolOutcome(String traceId, String tool, String status, String summary) {}

    /** 查询同一 bot:chatId 的历史事件（包含其派生的子 Agent 事件）。 */
    public List<Map<String, Object>> bySessionId(String sessionId) {
        flush();
        return db.read(conn -> {
            List<Map<String, Object>> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT payload_json FROM agent_events " +
                    "WHERE session_id = ? OR parent_session_id = ? ORDER BY id ASC")) {
                ps.setString(1, sessionId);
                ps.setString(2, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(parsePayload(rs.getString(1)));
                }
            }
            return rows;
        });
    }

    /** 最近若干条事件（正序返回，给监控页自动列出 trace）。 */
    public List<Map<String, Object>> recent(int limit) {
        flush();
        int effective = limit <= 0 ? 500 : Math.min(limit, 5_000);
        return db.read(conn -> {
            List<Map<String, Object>> rows = new ArrayList<>(effective);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT payload_json FROM agent_events ORDER BY id DESC LIMIT ?")) {
                ps.setInt(1, effective);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(parsePayload(rs.getString(1)));
                }
            }
            Collections.reverse(rows);
            return rows;
        });
    }

    /** 定时清理超过保留期的历史监控事件，防止 2C4G 磁盘无限增长。 */
    @Scheduled(fixedDelayString = "${feishu.monitor.prune-interval-ms:3600000}")
    public int pruneExpired() {
        long cutoff = System.currentTimeMillis() - Duration.ofDays(retentionDays).toMillis();
        return pruneBefore(cutoff);
    }

    public int pruneBefore(long cutoffEpochMs) {
        flush();
        if (db.isClosed()) return 0;
        int deleted = db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM agent_events WHERE ts_epoch_ms < ?")) {
                ps.setLong(1, cutoffEpochMs);
                return ps.executeUpdate();
            }
        });
        if (deleted > 0) {
            log.info("已清理过期监控事件 count={} cutoffEpochMs={}", deleted, cutoffEpochMs);
        }
        return deleted;
    }

    public Flux<Map<String, Object>> stream() {
        return sink.asFlux();
    }

    @PreDestroy
    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        writerThread.interrupt();
        try {
            writerThread.join(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!db.isClosed()) {
            flush();
        }
    }

    /** 中间件聚合模型/工具调用的入参、出参、耗时，只写一条详情事件，不改调用链。 */
    public MiddlewareBase middleware() {
        return new MiddlewareBase() {
            @Override
            public Set<ExtensionPoint> activePoints() {
                return EnumSet.of(ExtensionPoint.ON_MODEL_CALL, ExtensionPoint.ON_ACTING);
            }

            @Override
            public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                                                Function<ModelCallInput, Flux<AgentEvent>> next) {
                String requestKey = modelKey(ctx, "pending-" + UUID.randomUUID());
                String modelId = input != null && input.model() != null ? input.model().getModelName() : "-";
                String modelInput = modelInput(input);
                long start = System.nanoTime();
                modelCalls.put(requestKey, new CallStats(modelId, modelInput, start));
                return next.apply(input)
                        .doOnNext(event -> collectModelEvent(ctx, requestKey, event, modelId, modelInput, start))
                        .doFinally(sig -> modelCalls.remove(requestKey));
            }

            @Override
            public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                             Function<ActingInput, Flux<AgentEvent>> next) {
                List<String> trackedKeys = new ArrayList<>();
                if (input != null && input.toolCalls() != null) {
                    for (ToolUseBlock tool : input.toolCalls()) {
                        if (tool == null) continue;
                        String id = tool.getId() == null ? "-" : tool.getId();
                        String args = tool.getInput() == null ? "" : mapper.valueToTree(tool.getInput()).toString();
                        String key = traceKey(ctx) + ":" + id;
                        trackedKeys.add(key);
                        toolCalls.put(key, new CallStats(tool.getName(), args, System.nanoTime()));
                        detailEvent(ctx, "TOOL_CALL_DETAIL", "START", tool.getName(), id,
                                null, null, args, null, null, "-");
                    }
                }
                return next.apply(input)
                        .doOnNext(event -> collectToolEvent(ctx, event))
                        .doFinally(sig -> trackedKeys.forEach(toolCalls::remove));
            }
        };
    }

    private void writerLoop() {
        List<EventRow> batch = new ArrayList<>(BATCH_SIZE);
        while (running.get() || !writeQueue.isEmpty()) {
            try {
                EventRow first = writeQueue.poll(FLUSH_POLL_MS, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                writeQueue.drainTo(batch, BATCH_SIZE - 1);
                persistBatch(batch);
                batch.clear();
            } catch (InterruptedException e) {
                if (!running.get()) break;
            } catch (RuntimeException e) {
                log.warn("事件批量写入 SQLite 失败: {}", e.getMessage());
                batch.clear();
            }
        }
    }

    private void persistBatch(List<EventRow> batch) {
        if (batch.isEmpty() || db.isClosed()) return;
        db.writeTransaction(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO agent_events " +
                    "(event_id, ts_epoch_ms, ts_text, event_type, trace_id, message_id, session_id, " +
                    "parent_session_id, status, name, tool_call_id, summary, payload_json) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (EventRow r : batch) {
                    ps.setString(1, r.eventId());
                    ps.setLong(2, r.tsEpochMs());
                    ps.setString(3, r.tsText());
                    ps.setString(4, r.eventType());
                    ps.setString(5, r.traceId());
                    ps.setString(6, r.messageId());
                    ps.setString(7, r.sessionId());
                    ps.setString(8, r.parentSessionId());
                    ps.setString(9, r.status());
                    ps.setString(10, r.name());
                    ps.setString(11, r.toolCallId());
                    ps.setString(12, r.summary());
                    ps.setString(13, r.payloadJson());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return batch.size();
        });
    }

    private Map<String, Object> base(RuntimeContext context, String type, String status,
                                     String name, String toolCallId, String summary) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", UUID.randomUUID().toString().replace("-", ""));
        event.put("ts", LocalDateTime.now().toString());
        event.put("eventType", type);
        event.put("traceId", context == null ? "-" : str(context.get("feishu.traceId")));
        event.put("messageId", context == null ? "-" : str(context.get("feishu.messageId")));
        event.put("sessionId", context == null ? "-" : str(context.getSessionId()));
        event.put("parentSessionId", "-");
        event.put("userId", context == null ? "-" : str(context.getUserId()));
        event.put("runId", context == null ? "-" : str(context.getRunId()));
        event.put("turnId", "-");
        event.put("replyId", "-");
        event.put("source", null);
        event.put("name", name);
        event.put("status", status);
        event.put("toolCallId", toolCallId);
        event.put("summary", clip(LogSanitizer.redactSecrets(summary), MAX_SUMMARY));
        return event;
    }

    private void append(Map<String, Object> event, boolean persist) {
        sink.tryEmitNext(event);
        if (!persist) return;
        String json;
        try {
            json = mapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.warn("事件序列化失败: {}", e.getMessage());
            return;
        }
        EventRow row = new EventRow(
                str(event.get("eventId")),
                System.currentTimeMillis(),
                str(event.get("ts")),
                str(event.get("eventType")),
                str(event.get("traceId")),
                str(event.get("messageId")),
                str(event.get("sessionId")),
                str(event.get("parentSessionId")),
                str(event.get("status")),
                str(event.get("name")),
                str(event.get("toolCallId")),
                str(event.get("summary")),
                json
        );
        if (!writeQueue.offer(row)) {
            droppedCount.incrementAndGet();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parsePayload(String json) {
        try {
            return (Map<String, Object>) mapper.readValue(json, Map.class);
        } catch (JsonProcessingException e) {
            return Map.of("parseError", e.getMessage());
        }
    }

    private void collectModelEvent(RuntimeContext ctx, String pendingKey, AgentEvent event,
                                   String modelId, String modelInput, long start) {
        switch (event) {
            case ModelCallStartEvent e -> {
                String key = modelKey(ctx, e.getReplyId());
                CallStats stats = modelCalls.remove(pendingKey);
                if (stats == null) stats = new CallStats(modelId, modelInput, start);
                stats.output.setLength(0);
                modelCalls.put(key, stats);
            }
            case TextBlockDeltaEvent e -> appendModelOutput(ctx, e.getReplyId(), e.getDelta());
            case ThinkingBlockDeltaEvent e -> appendModelOutput(ctx, e.getReplyId(), e.getDelta());
            case ToolCallDeltaEvent e -> appendModelOutput(ctx, e.getReplyId(), e.getDelta());
            case ModelCallEndEvent e -> {
                String key = modelKey(ctx, e.getReplyId());
                CallStats stats = modelCalls.remove(key);
                if (stats == null) stats = new CallStats(modelId, modelInput, start);
                ChatUsage usage = e.getUsage();
                long durationMs = usage != null && usage.getTime() > 0
                        ? Math.round(usage.getTime() * 1000)
                        : (System.nanoTime() - stats.startNanos) / 1_000_000;
                detailEvent(ctx, "MODEL_CALL_DETAIL", "END", stats.name, null,
                        e.getReplyId(), stats.name, stats.input, stats.output.toString(), durationMs, null);
            }
            default -> {}
        }
    }

    private void collectToolEvent(RuntimeContext ctx, AgentEvent event) {
        switch (event) {
            case ToolResultTextDeltaEvent e -> appendToolOutput(ctx, e.getToolCallId(), e.getDelta());
            case ToolResultDataDeltaEvent e -> appendToolOutput(ctx, e.getToolCallId(), toJson(e.getData()));
            case ToolProgressEvent e -> {
                if (e.getText() != null && !e.getText().isBlank()) appendToolOutput(ctx, e.getToolCallId(), e.getText());
            }
            case ToolResultEndEvent e -> {
                String key = traceKey(ctx) + ":" + e.getToolCallId();
                CallStats stats = toolCalls.remove(key);
                long durationMs = stats == null ? 0 : (System.nanoTime() - stats.startNanos) / 1_000_000;
                detailEvent(ctx, "TOOL_CALL_DETAIL", String.valueOf(e.getState()), e.getToolCallName(),
                        e.getToolCallId(), e.getReplyId(), null,
                        stats == null ? null : stats.input, stats == null ? null : stats.output.toString(),
                        durationMs, null);
            }
            default -> {}
        }
    }

    private void detailEvent(RuntimeContext ctx, String type, String status, String name, String toolCallId,
                             String replyId, String modelId, String input, String output,
                             Long durationMs, String subagentSessionId) {
        Map<String, Object> e = base(ctx, type, status, name, toolCallId, output);
        if (replyId != null) e.put("replyId", replyId);
        if (modelId != null) e.put("modelId", modelId);
        if (durationMs != null) e.put("durationMs", durationMs);
        e.put("input", clip(LogSanitizer.redactSecrets(input), MAX_DETAIL));
        e.put("output", clip(LogSanitizer.redactSecrets(output), MAX_DETAIL));
        e.put("detail", true);
        if (subagentSessionId != null) e.put("subagentSessionId", subagentSessionId);
        append(e, true);
    }

    private void appendModelOutput(RuntimeContext ctx, String replyId, String delta) {
        if (delta == null || delta.isEmpty()) return;
        CallStats stats = modelCalls.get(modelKey(ctx, replyId));
        if (stats != null && stats.output.length() < MAX_DETAIL) stats.output.append(delta);
    }

    private void appendToolOutput(RuntimeContext ctx, String toolCallId, String delta) {
        if (delta == null || delta.isEmpty()) return;
        CallStats stats = toolCalls.get(traceKey(ctx) + ":" + toolCallId);
        if (stats != null && stats.output.length() < MAX_DETAIL) stats.output.append(delta);
    }

    private static boolean isHighFrequencyDelta(AgentEvent event) {
        return event instanceof TextBlockDeltaEvent
                || event instanceof ThinkingBlockDeltaEvent
                || event instanceof ToolCallDeltaEvent
                || event instanceof ToolResultTextDeltaEvent
                || event instanceof ToolResultDataDeltaEvent;
    }

    private static String modelInput(ModelCallInput input) {
        if (input == null || input.messages() == null) return "";
        try {
            return JsonUtils.getJsonCodec().toJson(input.messages());
        } catch (RuntimeException e) {
            return input.messages().toString();
        }
    }

    private static String toJson(Object value) {
        if (value == null) return "";
        try {
            return JsonUtils.getJsonCodec().toJson(value);
        } catch (RuntimeException e) {
            return String.valueOf(value);
        }
    }

    private static String modelKey(RuntimeContext ctx, String replyId) {
        return traceKey(ctx) + ":reply:" + str(replyId);
    }

    private static String traceKey(RuntimeContext ctx) {
        return ctx == null ? "-" : str(ctx.get("feishu.traceId"));
    }

    private static String eventName(AgentEvent event) {
        return switch (event) {
            case AgentStartEvent e -> e.getName();
            case ToolCallStartEvent e -> e.getToolCallName();
            case ToolCallEndEvent e -> e.getToolCallName();
            case ToolResultStartEvent e -> e.getToolCallName();
            case ToolResultEndEvent e -> e.getToolCallName();
            case ToolProgressEvent e -> e.getToolCallName();
            case ToolResultTextDeltaEvent e -> e.getToolCallName();
            default -> event.getClass().getSimpleName();
        };
    }

    private static String status(AgentEvent event) {
        return switch (event) {
            case ToolResultEndEvent e -> String.valueOf(e.getState());
            case AgentResultEvent ignored -> "RESULT";
            case AgentEndEvent ignored -> "END";
            case ModelCallEndEvent ignored -> "END";
            default -> event.getClass().getSimpleName().endsWith("EndEvent") ? "END" : "START";
        };
    }

    private static String toolCallId(AgentEvent event) {
        return switch (event) {
            case ToolCallStartEvent e -> e.getToolCallId();
            case ToolCallEndEvent e -> e.getToolCallId();
            case ToolResultStartEvent e -> e.getToolCallId();
            case ToolResultEndEvent e -> e.getToolCallId();
            case ToolProgressEvent e -> e.getToolCallId();
            case ToolResultTextDeltaEvent e -> e.getToolCallId();
            case ToolResultDataDeltaEvent e -> e.getToolCallId();
            default -> "-";
        };
    }

    private static String replyId(AgentEvent event) {
        return switch (event) {
            case AgentStartEvent e -> e.getReplyId();
            case AgentEndEvent e -> e.getReplyId();
            case ModelCallStartEvent e -> e.getReplyId();
            case ModelCallEndEvent e -> e.getReplyId();
            case ToolCallStartEvent e -> e.getReplyId();
            case ToolCallEndEvent e -> e.getReplyId();
            case ToolResultStartEvent e -> e.getReplyId();
            case ToolResultEndEvent e -> e.getReplyId();
            case ToolProgressEvent e -> e.getReplyId();
            case ToolResultTextDeltaEvent e -> e.getReplyId();
            default -> null;
        };
    }

    private static String summary(AgentEvent event) {
        return switch (event) {
            case AgentStartEvent e -> "name=" + e.getName() + ",role=" + e.getRole();
            case AgentResultEvent e -> {
                Msg result = e.getResult();
                yield result == null ? "" : String.valueOf(result.getTextContent());
            }
            case SubagentExposedEvent e -> "subagentId=" + e.getSubagentId() + ",sessionId=" + e.getSessionId();
            case ModelCallStartEvent ignored -> "model call start";
            case ModelCallEndEvent ignored -> "model call end";
            default -> event.getType().name();
        };
    }

    private static String str(Object value) {
        return value == null ? "-" : String.valueOf(value);
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        String oneLine = value.replace("\n", " ").replace("\r", " ").replace("\t", " ");
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "...";
    }

    private record EventRow(
            String eventId, long tsEpochMs, String tsText, String eventType,
            String traceId, String messageId, String sessionId, String parentSessionId,
            String status, String name, String toolCallId, String summary, String payloadJson) {}

    private static final class CallStats {
        private final String name;
        private final String input;
        private final long startNanos;
        private final StringBuilder output = new StringBuilder();

        private CallStats(String name, String input, long startNanos) {
            this.name = str(name);
            this.input = str(input);
            this.startNanos = startNanos;
        }
    }
}

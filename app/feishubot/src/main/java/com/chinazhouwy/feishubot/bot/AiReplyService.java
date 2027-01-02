package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.messaging.FeishuSender;
import com.chinazhouwy.feishubot.tool.FinanceWebTools;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.chinazhouwy.feishubot.schedule.BotTaskScheduler;
import com.chinazhouwy.feishubot.schedule.SchedTask;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.harness.agent.gateway.TurnLease;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 执行聊天回复与用户创建的定时任务。
 *
 * <p>核心职责：
 * <ul>
 *   <li>将可信 {@link ChatTarget} 写入 {@link RuntimeContext}，驱动动态画像中间件与无状态定时工具。</li>
 *   <li>通过 {@link SessionTurnCoordinator} 保障同会话串行排队、跨会话并发执行（R-001 A1/A2）。</li>
 *   <li>通过 {@link Phaser} 跟踪在途回合，在容器停机时等待在途调用自然结束再释放下游资源（R-001 A5）。</li>
 * </ul>
 */
@Service
public class AiReplyService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AiReplyService.class);
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration CHAT_LIMIT = Duration.ofMinutes(10);

    private final AgentFactory agentFactory;
    private final BotRegistry botRegistry;
    private final AgentEventStore eventStore;
    private final BotTaskScheduler scheduler;
    private final FeishuSender sender;
    private final MemoryEvolution evolution;
    private final SessionTurnCoordinator turnCoordinator;
    private final Phaser activeTurns = new Phaser(1);
    private final AtomicBoolean closing = new AtomicBoolean(false);

    public AiReplyService(AgentFactory agentFactory,
                          BotRegistry botRegistry,
                          AgentEventStore eventStore,
                          BotTaskScheduler scheduler,
                          FeishuSender sender,
                          MemoryEvolution evolution,
                          SessionTurnCoordinator turnCoordinator) {
        this.agentFactory = agentFactory;
        this.botRegistry = botRegistry;
        this.eventStore = eventStore;
        this.scheduler = scheduler;
        this.sender = sender;
        this.evolution = evolution;
        this.turnCoordinator = turnCoordinator;
        this.scheduler.bindExecutor(this::runScheduled);
    }

    /** 由监听器创建一次上下文，保证收到、排队、Agent 调用、发送同属一个 traceId。 */
    public RuntimeContext newContext(String chatId, String messageId) {
        Bot bot = botRegistry.defaultBot();
        RuntimeContext ctx = eventStore.newContext(bot.id() + ":" + chatId, messageId);
        ctx.put(ChatTarget.class, new ChatTarget(bot.id(), chatId, messageId));
        return ctx;
    }

    public String reply(String chatId, String userText, RuntimeContext context) {
        Bot bot = botRegistry.defaultBot();
        if (context.get(ChatTarget.class) == null) {
            context.put(ChatTarget.class, new ChatTarget(bot.id(), chatId));
        }
        String sessionKey = context.getSessionId();
        return switch (turnCoordinator.acquire(sessionKey)) {
            case SessionTurnCoordinator.AcquireResult.Acquired(TurnLease lease) -> {
                try (lease) {
                    yield executeTracked(bot, AgentFactory.EntryKind.CHAT, userText, context);
                }
            }
            case SessionTurnCoordinator.AcquireResult.QueueFull(int pending) -> {
                eventStore.appEvent(context, "TURN_REJECTED", "BUSY", bot.name(), "pending=" + pending);
                log.warn("同会话排队已满 sessionId={} pending={}", LogSanitizer.maskId(sessionKey), pending);
                yield "【" + bot.name() + "】当前会话还有 " + pending + " 条消息正在排队处理，请稍等上一轮完成后再发。";
            }
            case SessionTurnCoordinator.AcquireResult.TimedOut(Duration waited) -> {
                eventStore.appEvent(context, "TURN_TIMEOUT", "TIMEOUT", bot.name(), "waitedMs=" + waited.toMillis());
                log.warn("同会话排队等待超时 sessionId={} waitedMs={}", LogSanitizer.maskId(sessionKey), waited.toMillis());
                yield "【" + bot.name() + "】上一轮回复耗时较长，本次排队等待超时，请稍后重试。";
            }
            case SessionTurnCoordinator.AcquireResult.ShuttingDown() ->
                    "【" + bot.name() + "】助手正在平滑重启中，请稍后再试。";
        };
    }

    /** 后台用 traceId 把已发送的这一轮问答与同一轮的工具结果关联起来。 */
    public void recordCompletedReply(String chatId, String userText, String answer, RuntimeContext context) {
        if (evolution != null) {
            evolution.record(botRegistry.defaultBot().id(), chatId,
                    (String) context.get("feishu.traceId"), userText, answer);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void restoreScheduledTasks() {
        scheduler.restore(this::runScheduled);
    }

    /** 触发单次定时任务（包级可见，方便测试直接验证定时入口隔离与历史隔离）。 */
    public void runScheduled(SchedTask task) {
        String taskSessionId = task.botId() + ":task:" + task.taskId();
        RuntimeContext context = eventStore.newContext(taskSessionId, null);
        context.put(SchedTask.class, task);
        context.put(ChatTarget.class, new ChatTarget(task.botId(), task.chatId()));
        eventStore.appEvent(context, "SCHEDULED_TASK", "START", task.taskId(), LogSanitizer.preview(task.instruction(), 120));
        switch (turnCoordinator.acquire(taskSessionId)) {
            case SessionTurnCoordinator.AcquireResult.Acquired(TurnLease lease) -> {
                try (lease) {
                    Bot bot = botRegistry.requireBot(task.botId());
                    String answer = executeTracked(bot, AgentFactory.EntryKind.SCHEDULED, task.instruction(), context);
                    answer = ReplyModelMiddleware.format(context, answer);
                    sender.sendText(task.chatId(), answer);
                    eventStore.appEvent(context, "MESSAGE_SENT", "OK", "feishu", LogSanitizer.preview(answer, 120));
                    eventStore.appEvent(context, "SCHEDULED_TASK", "OK", task.taskId(), null);
                } catch (Exception e) {
                    eventStore.appEvent(context, "SCHEDULED_TASK", "FAILED", task.taskId(),
                            LogSanitizer.redactSecrets(e.getMessage()));
                    log.error("定时任务执行失败 bot={} taskId={}", task.botId(), task.taskId(), e);
                }
            }
            case SessionTurnCoordinator.AcquireResult.QueueFull ignored ->
                    eventStore.appEvent(context, "SCHEDULED_TASK", "SKIPPED_BUSY", task.taskId(), "previous run active");
            case SessionTurnCoordinator.AcquireResult.TimedOut ignored ->
                    eventStore.appEvent(context, "SCHEDULED_TASK", "TIMEOUT", task.taskId(), "turn gate timeout");
            case SessionTurnCoordinator.AcquireResult.ShuttingDown ignored ->
                    eventStore.appEvent(context, "SCHEDULED_TASK", "SKIPPED_SHUTDOWN", task.taskId(), null);
        }
    }

    private String executeTracked(Bot bot, AgentFactory.EntryKind entryKind, String userText, RuntimeContext context) {
        if (closing.get()) {
            return "【" + bot.name() + "】助手正在关闭，请稍后再试。";
        }
        activeTurns.register();
        try {
            return run(bot, entryKind, userText, context);
        } finally {
            activeTurns.arriveAndDeregister();
        }
    }

    private String run(Bot bot, AgentFactory.EntryKind entryKind, String userText, RuntimeContext context) {
        String sessionId = context.getSessionId();
        log.info("开始执行 Agent 回合 bot={} entry={} sessionId={} inputLen={}",
                bot.id(), entryKind, LogSanitizer.maskId(sessionId), userText == null ? 0 : userText.length());
        ReActAgent agent = agentFactory.agentFor(bot, entryKind);
        try {
            var sources = new FinanceWebTools.Sources();
            context.put(FinanceWebTools.Sources.class, sources);
            SchedTask scheduled = context.get(SchedTask.class);
            var turn = new TaskModel.Turn(scheduled == null ? "" : scheduled.taskId(),
                    java.util.concurrent.ConcurrentHashMap.newKeySet());
            // Time silence between raw events, including child-agent progress, before filtering to the final reply.
            String answer = agent.streamEvents(userText, context)
                    .timeout(IDLE_TIMEOUT)
                    .doOnNext(event -> {
                        if (event instanceof ExceedMaxItersEvent limit) context.put(ExceedMaxItersEvent.class, limit);
                        eventStore.agentEvent(context, event);
                    })
                    .filter(AgentResultEvent.class::isInstance)
                    .map(event -> ((AgentResultEvent) event).getResult())
                    .filter(result -> result != null && result.getTextContent() != null)
                    .map(result -> result.getTextContent())
                    .contextWrite(ctx -> ctx.put(TaskModel.Turn.class, turn).put(RuntimeContext.class, context))
                    .blockLast(entryKind == AgentFactory.EntryKind.CHAT ? CHAT_LIMIT : IDLE_TIMEOUT);
            String text = answer == null || answer.isBlank() ? "（模型返回了空回复）" : sources.appendTo(answer);
            boolean limited = context.get(ExceedMaxItersEvent.class) != null;
            if (limited) {
                text = "阶段总结 · 已达到 " + agent.getMaxIters() + " 轮上限，本轮已停止，未自动续跑。\n\n" + text;
            }
            eventStore.appEvent(context, "AGENT_REPLY", limited ? "LIMIT" : "OK", bot.name(), LogSanitizer.preview(text, 120));
            log.info("Agent 回合完成 bot={} entry={} sessionId={} replyLen={}",
                    bot.id(), entryKind, LogSanitizer.maskId(sessionId), text.length());
            return "【" + bot.name() + "】" + text;
        } catch (Exception e) {
            eventStore.appEvent(context, "AGENT_REPLY", "FAILED", bot.name(),
                    LogSanitizer.redactSecrets(String.valueOf(e.getMessage())));
            log.error("Agent 回合失败 bot={} entry={} sessionId={} err={}",
                    bot.id(), entryKind, LogSanitizer.maskId(sessionId),
                    LogSanitizer.redactSecrets(e.getMessage()), e);
            throw e;
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        turnCoordinator.beginShutdown();
        int phase = activeTurns.arrive();
        if (activeTurns.getRegisteredParties() > 1) {
            try {
                activeTurns.awaitAdvanceInterruptibly(phase, 30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("等待在途 Agent 回合结束时被中断");
            } catch (TimeoutException e) {
                log.warn("等待在途 Agent 回合结束超时（>30s），继续停机");
            }
        }
        log.info("AiReplyService 已完成在途回合排空");
    }
}

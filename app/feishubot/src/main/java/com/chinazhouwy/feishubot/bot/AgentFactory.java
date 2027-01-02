package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.monitor.ModelRequestLogMiddleware;
import com.chinazhouwy.feishubot.schedule.ScheduleTaskTool;
import com.chinazhouwy.feishubot.tool.DeepSeekWebTools;
import com.chinazhouwy.feishubot.tool.FinanceWebTools;
import com.chinazhouwy.feishubot.tool.FeishuTools;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import com.chinazhouwy.feishubot.tool.ServerSandboxTools;
import com.chinazhouwy.feishubot.tool.ToolList;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.context.LearnedContextWindows;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.RepeatedFailureGuard;
import io.agentscope.harness.agent.middleware.ToolResultEvictionMiddleware;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按「Bot + 执行入口（CHAT / SCHEDULED）」复用长生命周期 {@link ReActAgent} 的工厂与生命周期持有者。
 *
 * <p>核心架构与优化设计：
 * <ul>
 *   <li>消除每轮重建 {@code Toolkit}（工具反射扫描）与 {@code ReActAgent} 实例的开销。</li>
 *   <li>聊天入口与定时入口严格隔离工具箱：定时入口不注册 {@code schedule_task}/{@code stop_task} 与 {@code quant_backtest}（R-001 A4）。</li>
 *   <li>显式装配 AgentScope 2.1.0-beta2 核心中间件链：动态画像注入 → 大工具结果卸载 → 上下文自动压缩 → 重复失败熔断 → 脱敏日志与 SQLite 监控。</li>
 *   <li>容器退出时统一关闭每个复用实例恰好一次，避免每轮误关或重复关闭（R-001 A5）。</li>
 * </ul>
 */
public class AgentFactory implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AgentFactory.class);

    public enum EntryKind {
        CHAT,
        SCHEDULED
    }

    private record AgentKey(String botId, EntryKind entryKind) {}

    private final AiConfig.TaskModels models;
    private final AgentStateStore stateStore;
    private final FeishuTools tools;
    private final DeepSeekWebTools webTools;
    private final ScheduleTaskTool scheduleTaskTool;
    private final QuantResearchTool quantResearchTool;
    private final ServerSandboxTools serverSandboxTools;
    private final AgentEventStore eventStore;
    private final AgentWorkspace workspace;
    private final LearnedContextWindows learnedWindows = new LearnedContextWindows();
    private final ConcurrentHashMap<AgentKey, ReActAgent> agents = new ConcurrentHashMap<>();
    private final AtomicInteger createdCount = new AtomicInteger();
    private final AtomicInteger closedCount = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public AgentFactory(Model model,
                        AgentStateStore stateStore,
                        FeishuTools tools,
                        DeepSeekWebTools webTools,
                        ScheduleTaskTool scheduleTaskTool,
                        QuantResearchTool quantResearchTool,
                        AgentEventStore eventStore,
                        AgentWorkspace workspace) {
        this(model, stateStore, tools, webTools, scheduleTaskTool, quantResearchTool, null, eventStore, workspace);
    }

    public AgentFactory(Model model,
                        AgentStateStore stateStore,
                        FeishuTools tools,
                        DeepSeekWebTools webTools,
                        ScheduleTaskTool scheduleTaskTool,
                        QuantResearchTool quantResearchTool,
                        ServerSandboxTools serverSandboxTools,
                        AgentEventStore eventStore,
                        AgentWorkspace workspace) {
        this(new AiConfig.TaskModels(model, model, model, model), stateStore, tools, webTools,
                scheduleTaskTool, quantResearchTool, serverSandboxTools, eventStore, workspace);
    }

    AgentFactory(AiConfig.TaskModels models, AgentStateStore stateStore, FeishuTools tools,
                 DeepSeekWebTools webTools, ScheduleTaskTool scheduleTaskTool, QuantResearchTool quantResearchTool,
                 ServerSandboxTools serverSandboxTools, AgentEventStore eventStore, AgentWorkspace workspace) {
        this.models = models;
        this.stateStore = stateStore;
        this.tools = tools;
        this.webTools = webTools;
        this.scheduleTaskTool = scheduleTaskTool;
        this.quantResearchTool = quantResearchTool;
        this.serverSandboxTools = serverSandboxTools;
        this.eventStore = eventStore;
        this.workspace = workspace;
    }

    /** 获取并复用指定 Bot 与入口的 ReActAgent 实例。 */
    public ReActAgent agentFor(Bot bot, EntryKind entryKind) {
        if (closed.get()) {
            throw new IllegalStateException("AgentFactory 已关闭，不能继续创建或获取 Agent");
        }
        return agents.computeIfAbsent(new AgentKey(bot.id(), entryKind), key -> buildAgent(bot, entryKind));
    }

    public int createdCount() {
        return createdCount.get();
    }

    public int closedCount() {
        return closedCount.get();
    }

    private ReActAgent buildAgent(Bot bot, EntryKind entryKind) {
        Model model = entryKind == EntryKind.CHAT ? models.chat() : models.scheduled();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);
        if (webTools != null && webTools.isEnabled()) {
            toolkit.registerTool(webTools);
        } else {
            toolkit.registerTool(new FinanceWebTools());
        }
        toolkit.registerAgentTool(tools.createSubAgentTool(models.child(), stateStore, webTools, eventStore));
        // 仅聊天入口开放定时任务管理、量化研究与服务器沙箱工具，定时执行入口在结构层面彻底隔离。
        if (entryKind == EntryKind.CHAT) {
            if (scheduleTaskTool != null) {
                toolkit.registerTool(scheduleTaskTool);
            }
            if (quantResearchTool != null) {
                toolkit.registerTool(quantResearchTool);
            }
            if (serverSandboxTools != null) {
                toolkit.registerTool(serverSandboxTools);
                toolkit.registerTool(serverSandboxTools.reviewer());
            }
        }
        toolkit.registerTool(new ToolList());

        ToolResultEvictionConfig evictionConfig = ToolResultEvictionConfig.builder()
                .maxResultChars(16_000)
                .previewChars(1_500)
                .evictionPath(".evicted-tool-results")
                .excludedToolNames(Set.of("read", "list_tools"))
                .build();

        CompactionConfig compactionConfig = CompactionConfig.builder()
                .triggerMessages(40)
                .keepMessages(12)
                .flushBeforeCompact(false)
                .build();

        var builder = ReActAgent.builder()
                .name(bot.id() + (entryKind == EntryKind.SCHEDULED ? "-scheduled" : ""))
                .model(model)
                .toolkit(toolkit)
                .stateStore(stateStore)
                .conflictPolicy(ConflictPolicy.APPEND_MERGE)
                .middleware(new WorkspacePromptMiddleware(workspace))
                .middleware(new ToolResultEvictionMiddleware(tools.filesystem(), evictionConfig))
                .middleware(new CompactionMiddleware(null, model, compactionConfig, learnedWindows, false))
                .middleware(new RepeatedFailureGuard())
                .middleware(new ModelRequestLogMiddleware())
                .middleware(new ReplyModelMiddleware())
                .middleware(eventStore.middleware());
        if (entryKind == EntryKind.CHAT) {
            // AgentScope 仅接受正整数。聊天由 AiReplyService 的空闲和总时限约束。
            builder.maxIters(Integer.MAX_VALUE);
        }
        ReActAgent agent = builder.build();
        createdCount.incrementAndGet();
        log.info("已装配并缓存复用 Agent botId={} entry={} tools={}",
                bot.id(), entryKind, toolkit.getToolSchemas().size());
        return agent;
    }

    @PreDestroy
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (var entry : agents.entrySet()) {
            try {
                entry.getValue().close();
                closedCount.incrementAndGet();
            } catch (Exception e) {
                log.warn("关闭 Agent 失败 key={}", entry.getKey(), e);
            }
        }
        agents.clear();
        log.info("AgentFactory 已优雅关闭 created={} closed={}", createdCount.get(), closedCount.get());
    }
}

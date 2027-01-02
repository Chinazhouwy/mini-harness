package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.tool.GeminiIntent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.middleware.MiddlewareBase;
import reactor.core.publisher.Mono;

import java.util.EnumSet;
import java.util.Set;

/**
 * 基于 AgentScope 2.1 {@link ExtensionPoint#ON_SYSTEM_PROMPT} 的每轮动态画像注入中间件。
 *
 * <p>配合按入口复用的长生命周期 {@code ReActAgent}：
 * <ul>
 *   <li>每轮执行前从 {@link RuntimeContext} 读取可信 {@link ChatTarget}（botId + chatId）。</li>
 *   <li>实时从 {@link AgentWorkspace} 读取该会话最新的四份 Markdown 画像，避免跨会话串味（R-001 A1）并支持两轮之间热更新（R-001 A3）。</li>
 * </ul>
 */
public final class WorkspacePromptMiddleware implements MiddlewareBase {
    private final AgentWorkspace workspace;

    public WorkspacePromptMiddleware(AgentWorkspace workspace) {
        this.workspace = workspace;
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
    }

    @Override
    public int order() {
        return -100;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        ChatTarget target = ctx == null ? null : ctx.get(ChatTarget.class);
        if (target == null) {
            return Mono.just(currentPrompt == null ? "" : currentPrompt);
        }
        return Mono.fromSupplier(() -> {
            String profilePrompt = workspace.systemPrompt(target.botId(), target.chatId());
            String prompt = currentPrompt == null || currentPrompt.isBlank() ? profilePrompt
                    : profilePrompt.isBlank() ? currentPrompt : profilePrompt + "\n\n" + currentPrompt;
            var intent = ctx.get(GeminiIntent.Kind.class);
            if (intent == null) return prompt;
            return prompt + "\n\n本轮真实路由（优先于历史推测）：" + GeminiIntent.channelReport(intent)
                    + " 分类=" + intent + "。不要把缺少独立审核工具说成通道故障。排查服务用 server_status，"
                    + "清单可能不全。量化沙箱只用于公开行情计算，不可探查宿主机、凭据或服务。";
        });
    }
}

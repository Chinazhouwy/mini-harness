package com.chinazhouwy.feishubot.bot;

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
            if (currentPrompt == null || currentPrompt.isBlank()) {
                return profilePrompt;
            }
            return profilePrompt.isBlank() ? currentPrompt : profilePrompt + "\n\n" + currentPrompt;
        });
    }
}

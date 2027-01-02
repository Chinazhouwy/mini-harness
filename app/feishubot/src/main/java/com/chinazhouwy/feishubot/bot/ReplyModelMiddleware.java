package com.chinazhouwy.feishubot.bot;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import reactor.core.publisher.Flux;

import java.util.Set;
import java.util.function.Function;

/** Capture the completed inference for this turn. Only decorate outgoing replies. */
public final class ReplyModelMiddleware implements MiddlewareBase {
    private record Label(String value) {}

    @Override public Set<ExtensionPoint> activePoints() {
        return Set.of(ExtensionPoint.ON_MODEL_CALL);
    }

    @Override public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext context,
            ModelCallInput input, Function<ModelCallInput, Flux<AgentEvent>> next) {
        return Flux.deferContextual(view -> next.apply(input).doOnComplete(() -> {
            RuntimeContext owner = view.get(RuntimeContext.class);
            if (input.model() instanceof TaskModel route) {
                recordGo(owner, route.actualName(view.get(TaskModel.Turn.class)));
            } else {
                owner.put(Label.class, new Label(input.model().getModelName()));
            }
        }));
    }

    public static void recordGo(RuntimeContext context, String model) {
        context.put(Label.class, new Label(goLabel(model)));
    }

    public static String goLabel(String model) {
        if ("gemini-4-neon-xhigh".equals(model)) return "Google Antigravity · Gemini Neon XHigh";
        String name = switch (model) {
            case "deepseek-v4.1-flash" -> "DeepSeek V4.1 Flash";
            case "deepseek-v4.1-flash-fast" -> "DeepSeek V4.1 Flash Fast";
            case "deepseek-v4-pro" -> "DeepSeek V4 Pro";
            case "minimax-m4" -> "MiniMax M4";
            case "kimi-k3.1-pro" -> "Kimi K3.1 Pro";
            case "glm-5.3" -> "GLM-5.3";
            default -> model;
        };
        return "OpenCode Go · " + name;
    }

    public static String formatGo(String model, String answer) {
        String safe = answer == null ? "" : answer.replaceFirst("^【[^】]{1,16}】", "");
        return "模型 · " + goLabel(model) + "\n──────────\n" + safe;
    }

    public static String format(RuntimeContext context, String answer) {
        Label label = context.get(Label.class);
        return label == null ? answer : "模型 · " + label.value() + "\n──────────\n"
                + answer.replaceFirst("^【[^】]{1,16}】", "");
    }
}

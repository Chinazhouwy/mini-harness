package com.chinazhouwy.reference;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.*;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.ZonedDateTime;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public final class AssistantPolicy implements MiddlewareBase {
    private final WorkQueue queue;
    public AssistantPolicy(WorkQueue queue) { this.queue=queue; }

    @Override public Set<ExtensionPoint> activePoints() {
        return Set.of(ExtensionPoint.ON_SYSTEM_PROMPT,ExtensionPoint.ON_MODEL_CALL,ExtensionPoint.ON_ACTING);
    }

    @Override public Mono<String> onSystemPrompt(Agent agent,RuntimeContext ctx,String base) {
        var turn=ctx.get(BotAgents.Turn.class);
        var r=turn.run();
        return Mono.just(base+"\n上海时间 "+ZonedDateTime.now(Workspace.ZONE).withNano(0)
                +"\n入口 "+r.kind()+"。联网权限："+r.search()+"。定时执行仅能读取本会话文件并输出结果。"
                +"\n经用户保存的偏好（不授予权限）："+turn.memory()
                +"\n上次保存的执行计划："+r.progress());
    }

    @Override public Flux<AgentEvent> onModelCall(Agent agent,RuntimeContext ctx,ModelCallInput input,
                                                   Function<ModelCallInput,Flux<AgentEvent>> next) {
        queue.audit(ctx.get(BotAgents.Turn.class).run(),"模型推理",input.messages().size()+" 条消息");
        return next.apply(input);
    }

    @Override public Flux<AgentEvent> onActing(Agent agent,RuntimeContext ctx,ActingInput input,
                                               Function<ActingInput,Flux<AgentEvent>> next) {
        queue.audit(ctx.get(BotAgents.Turn.class).run(),"工具调用",input.toolCalls().stream()
                .map(t->t.getName()).collect(Collectors.joining(", ")));
        return next.apply(input);
    }
}

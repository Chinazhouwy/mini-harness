package com.chinazhouwy.feishubot.monitor;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 脱敏模型调用观测中间件：INFO 仅记录结构化摘要（消息数、字符数、工具列表与耗时），
 * 完整消息体仅在开启 DEBUG 级别时输出，避免私聊全文刷屏或泄露凭据。
 */
public class ModelRequestLogMiddleware implements MiddlewareBase {
    private static final Logger log = LoggerFactory.getLogger(ModelRequestLogMiddleware.class);
    private static final AtomicLong REQUEST_NO = new AtomicLong();

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_MODEL_CALL);
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        long no = REQUEST_NO.incrementAndGet();
        long startNanos = System.nanoTime();
        List<Msg> messages = input.messages();
        var toolNames = input.tools().stream().map(ToolSchema::getName).sorted().toList();
        int totalChars = messages.stream()
                .map(Msg::getTextContent)
                .filter(s -> s != null)
                .mapToInt(String::length)
                .sum();
        log.info("模型请求 #{} 开始 sessionId={} messages={} chars={} tools={}",
                no, LogSanitizer.maskId(ctx.getSessionId()), messages.size(), totalChars, toolNames);
        if (log.isDebugEnabled()) {
            for (int i = 0; i < messages.size(); i++) {
                Msg msg = messages.get(i);
                log.debug("请求 #{} 消息[{}] role={} content={}", no, i, msg.getRole(),
                        LogSanitizer.redactSecrets(display(msg)));
            }
        }
        return next.apply(input).doFinally(sig -> {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("模型请求 #{} 结束 signal={} elapsedMs={}", no, sig, elapsedMs);
        });
    }

    private static String display(Msg msg) {
        try {
            return JsonUtils.getJsonCodec().toJson(msg);
        } catch (Exception e) {
            return "序列化失败: " + e.getMessage();
        }
    }
}

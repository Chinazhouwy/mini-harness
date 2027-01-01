package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.config.ModelConfig.Task;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.search.ToolSearchMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/** Switch an inference, never replay an agent turn or its tools. */
record TaskModel(Task task, Model primary, Model backup, Duration firstToken,
                 Map<String, TaskModel> overrides) implements Model {
    TaskModel(Task task, Model primary, Model backup, Duration firstToken) {
        this(task, primary, backup, firstToken, Map.of());
    }

    record Turn(String taskId, Set<Task> switched) {}

    private static final Logger log = LoggerFactory.getLogger(TaskModel.class);

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.deferContextual(context -> {
            Turn turn = context.getOrDefault(Turn.class, null);
            TaskModel selected = turn == null ? this : overrides.getOrDefault(turn.taskId(), this);
            return selected.request(messages, tools, options, turn);
        });
    }

    String actualName(Turn turn) {
        var selected = overrides.getOrDefault(turn.taskId(), this);
        return (turn.switched().contains(task) ? selected.backup : selected.primary).getModelName();
    }

    private Flux<ChatResponse> request(List<Msg> messages, List<ToolSchema> tools,
                                       GenerateOptions options, Turn turn) {
        if (turn != null && turn.switched().contains(task)) {
            return backup.stream(messages, tools, options);
        }
        return Flux.defer(() -> primary.stream(messages, tools, options))
                .timeout(Mono.delay(firstToken), ignored -> Mono.never())
                .switchOnFirst((first, stream) -> {
                    if (!first.isOnError() || !transientFailure(first.getThrowable())) return stream;
                    if (turn != null) turn.switched().add(task);
                    log.warn("model_failover task={} primary={} backup={} cause={}", task,
                            getModelName(), backup.getModelName(), first.getThrowable().getClass().getSimpleName());
                    return backup.stream(messages, tools, options);
                });
    }

    static boolean transientFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelHttpException http && http.getStatusCode() != null) {
                return http.isRetryableHttpStatus() || http.getStatusCode() == 408;
            }
            if (cause instanceof TimeoutException || cause instanceof ConnectException
                    || cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) return true;
        }
        return false;
    }

    public String getModelName() { return primary.getModelName(); }
    public boolean observesProviderAttempts() { return primary.observesProviderAttempts(); }
    public ToolSearchMode getToolSearchMode() { return primary.getToolSearchMode(); }
    public boolean supportsToolChoiceSpecific() {
        return primary.supportsToolChoiceSpecific() && backup.supportsToolChoiceSpecific();
    }
    public int getContextWindowSize() {
        return Math.min(primary.getContextWindowSize(), backup.getContextWindowSize());
    }
}

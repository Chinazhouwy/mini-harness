package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.config.ModelConfig;
import com.chinazhouwy.feishubot.config.ModelConfig.Task;
import com.chinazhouwy.feishubot.config.ModelConfig.Target;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.persistence.SqliteAgentStateStore;
import com.chinazhouwy.feishubot.schedule.ScheduleTaskTool;
import com.chinazhouwy.feishubot.tool.DeepSeekWebTools;
import com.chinazhouwy.feishubot.tool.FeishuTools;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import com.chinazhouwy.feishubot.tool.ServerSandboxTools;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/** 装配模型配置、AgentScope 2.1 OpenAI 兼容模型与复用 AgentFactory。 */
@Configuration(proxyBeanMethods = false)
public class AiConfig {
    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    @Bean
    @ConditionalOnMissingBean(ModelConfig.class)
    public ModelConfig modelConfig() throws IOException {
        return ModelConfig.load();
    }

    @Bean
    @ConditionalOnMissingBean(Model.class)
    public Model openAIChatModel(ModelConfig config) {
        return build(config, config.isOpenCodeGo() ? config.route(Task.CHAT).primary() : new Target(config.model(), null));
    }

    private Model build(ModelConfig config, Target target) {
        OpenAIChatModel.Builder builder = OpenAIChatModel.builder()
                .apiKey(config.apiKey())
                .baseUrl(config.baseUrl())
                .modelName(target.id())
                .nativeStructuredOutput(false)
                .stream(true);
        if (config.isOpenCodeGo()) {
            var options = GenerateOptions.builder()
                    .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                    .additionalHeader("User-Agent", "opencode/1.0")
                    .additionalHeader("x-opencode-session", "ses_miniharness_feishubot");
            if (target.effort() != null) options.reasoningEffort(target.effort());
            builder.generateOptions(options.build());
        }

        return builder.build();
    }

    record TaskModels(Model chat, Model scheduled, Model child, Model memory) {}

    @Bean
    TaskModels taskModels(Model model, ModelConfig config) {
        if (!config.isOpenCodeGo()) return new TaskModels(model, model, model, model);
        log.info("model_config provider={} model={}", config.provider(), config.model());
        var cache = new HashMap<Target, Model>();
        cache.put(config.route(Task.CHAT).primary(), model);
        Function<Target, Model> lookup = id -> cache.computeIfAbsent(id, name -> build(config, name));
        var overrides = new HashMap<String, TaskModel>();
        ModelConfig.scheduledOverrides(System.getenv()).forEach((id, pair) ->
                overrides.put(id, new TaskModel(Task.SCHEDULED, lookup.apply(pair.primary()),
                        lookup.apply(pair.backup()), Duration.ofSeconds(45))));
        Function<Task, Model> route = task -> {
            var pair = config.route(task);
            log.info("model_route task={} primary={} backup={}", task, pair.primary(), pair.backup());
            return new TaskModel(task, lookup.apply(pair.primary()), lookup.apply(pair.backup()),
                    Duration.ofSeconds(45), task == Task.SCHEDULED ? Map.copyOf(overrides) : Map.of());
        };
        var quant = config.route(Task.QUANT);
        log.info("model_route task=QUANT primary={} backup={} scheduledOverrides={}",
                quant.primary(), quant.backup(), overrides.size());
        return new TaskModels(route.apply(Task.CHAT), route.apply(Task.SCHEDULED),
                route.apply(Task.SUBAGENT), route.apply(Task.MEMORY));
    }

    @Bean
    public AgentFactory agentFactory(TaskModels models,
                                     SqliteAgentStateStore stateStore,
                                     FeishuTools tools,
                                     DeepSeekWebTools webTools,
                                     ScheduleTaskTool scheduleTaskTool,
                                     QuantResearchTool quantResearchTool,
                                     ServerSandboxTools serverSandboxTools,
                                     AgentEventStore eventStore,
                                     AgentWorkspace workspace) {
        return new AgentFactory(models, stateStore, tools, webTools,
                scheduleTaskTool, quantResearchTool, serverSandboxTools, eventStore, workspace);
    }
}

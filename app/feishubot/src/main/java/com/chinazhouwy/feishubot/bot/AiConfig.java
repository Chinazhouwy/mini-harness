package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.config.ModelConfig;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.persistence.SqliteAgentStateStore;
import com.chinazhouwy.feishubot.schedule.ScheduleTaskTool;
import com.chinazhouwy.feishubot.tool.DeepSeekWebTools;
import com.chinazhouwy.feishubot.tool.FeishuTools;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import com.chinazhouwy.feishubot.tool.ServerSandboxTools;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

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
    public OpenAIChatModel openAIChatModel(ModelConfig config) {
        OpenAIChatModel.Builder builder = OpenAIChatModel.builder()
                .apiKey(config.apiKey())
                .baseUrl(config.baseUrl())
                .modelName(config.model())
                .nativeStructuredOutput(false)
                .stream(true);
        if (config.isOpenCodeGo()) {
            builder.generateOptions(GenerateOptions.builder()
                    .additionalHeader("User-Agent", "opencode/1.0")
                    .additionalHeader("x-opencode-session", "ses_miniharness_feishubot")
                    .build());
        }
        log.info("已装配主对话与后台模型 {}", config.safeSummary());
        return builder.build();
    }

    @Bean
    public AgentFactory agentFactory(Model model,
                                     SqliteAgentStateStore stateStore,
                                     FeishuTools tools,
                                     DeepSeekWebTools webTools,
                                     ScheduleTaskTool scheduleTaskTool,
                                     QuantResearchTool quantResearchTool,
                                     ServerSandboxTools serverSandboxTools,
                                     AgentEventStore eventStore,
                                     AgentWorkspace workspace) {
        return new AgentFactory(model, stateStore, tools, webTools,
                scheduleTaskTool, quantResearchTool, serverSandboxTools, eventStore, workspace);
    }
}

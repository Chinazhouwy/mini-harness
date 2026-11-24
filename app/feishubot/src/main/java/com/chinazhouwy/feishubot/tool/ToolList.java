package com.chinazhouwy.feishubot.tool;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;

import java.util.Comparator;
import java.util.stream.Collectors;

public final class ToolList {
    @Tool(name = "list_tools", description = "查询当前 Agent 可用的工具及其用途。用户询问工具或能力时调用。")
    public ToolResultBlock listTools(Agent agent) {
        // AgentScope 注入调用者。读取它实际使用的工具箱，避免拿到装配时的副本。
        var toolkit = agent == null ? null : agent.getToolkit();
        if (toolkit == null) {
            return ToolResultBlock.error("当前没有可查询的 Agent 工具箱。");
        }
        String tools = toolkit.getToolSchemas().stream()
                .sorted(Comparator.comparing(ToolSchema::getName))
                .map(tool -> tool.getName() + "：" + tool.getDescription())
                .collect(Collectors.joining("\n"));
        return ToolResultBlock.success(tools);
    }
}

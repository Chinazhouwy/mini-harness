package com.chinazhouwy.feishubot.bot;

/** 放入 AgentScope RuntimeContext 的可信会话目标，供中间件与无状态工具在复用 Agent 下隔离会话。 */
public record ChatTarget(String botId, String chatId) {
    public ChatTarget {
        if (botId == null || botId.isBlank()) throw new IllegalArgumentException("botId 不能为空");
        if (chatId == null || chatId.isBlank()) throw new IllegalArgumentException("chatId 不能为空");
    }
}

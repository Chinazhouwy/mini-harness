package com.chinazhouwy.feishubot.bot;

/** 放入 AgentScope RuntimeContext 的可信会话目标，供中间件与无状态工具在复用 Agent 下隔离会话并传递请求幂等键。 */
public record ChatTarget(String botId, String chatId, String messageId) {
    public ChatTarget(String botId, String chatId) {
        this(botId, chatId, null);
    }

    public ChatTarget {
        if (botId == null || botId.isBlank()) throw new IllegalArgumentException("botId 不能为空");
        if (chatId == null || chatId.isBlank()) throw new IllegalArgumentException("chatId 不能为空");
        messageId = (messageId == null || messageId.isBlank()) ? null : messageId.trim();
    }
}

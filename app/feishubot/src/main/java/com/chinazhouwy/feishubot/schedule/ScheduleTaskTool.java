package com.chinazhouwy.feishubot.schedule;

import com.chinazhouwy.feishubot.bot.ChatTarget;
import com.chinazhouwy.feishubot.reminder.MarketObservationService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 无状态定时任务管理工具：仅注册在聊天入口的复用 Agent 上。
 * 每次调用通过 AgentScope 注入的 {@link RuntimeContext} 读取可信 {@link ChatTarget}，
 * 既避免每轮重建 Toolkit，又确保不同并发会话的任务投递目标严格隔离（R-001 A1/A4）。
 */
@Component
public final class ScheduleTaskTool {
    private static final Logger log = LoggerFactory.getLogger(ScheduleTaskTool.class);

    private final BotTaskScheduler scheduler;
    private final MarketObservationService observationService;

    public ScheduleTaskTool(BotTaskScheduler scheduler) {
        this(scheduler, null);
    }

    @Autowired
    public ScheduleTaskTool(BotTaskScheduler scheduler, MarketObservationService observationService) {
        this.scheduler = scheduler;
        this.observationService = observationService;
    }

    @Tool(name = "schedule_task", description = "当用户明确要求定期执行一项任务时，创建定时任务并返回任务 ID。"
            + "任务由当前 Bot 执行，结果发回当前飞书会话。")
    public ToolResultBlock scheduleTask(
            RuntimeContext context,
            @ToolParam(name = "cron", description = "Spring 六段 cron，时区为 Asia/Shanghai。每天 9 点是 0 0 9 * * *")
                    String cron,
            @ToolParam(name = "instruction", description = "每次触发时交给 Bot 的完整任务指令") String instruction) {
        ChatTarget target = context == null ? null : context.get(ChatTarget.class);
        if (target == null) {
            return ToolResultBlock.error("当前上下文缺少会话目标，无法创建定时任务。");
        }
        if (cron == null || cron.isBlank() || instruction == null || instruction.isBlank()) {
            return ToolResultBlock.error("请提供 cron 和任务指令。");
        }

        var task = new SchedTask(UUID.randomUUID().toString(), target.botId(), cron, instruction, target.chatId());
        try {
            scheduler.register(task);
        } catch (IllegalArgumentException e) {
            return ToolResultBlock.error("创建定时任务失败：" + e.getMessage());
        } catch (RuntimeException e) {
            log.error("定时任务落盘失败 taskId={}", task.taskId(), e);
            return ToolResultBlock.error("定时任务保存失败，请稍后重试。");
        }
        return ToolResultBlock.success("已创建任务 " + task.taskId()
                + "，cron 为 " + task.cron() + "，时区为 " + task.zoneId() + "。已保存到 SQLite，重启后会恢复。");
    }

    @Tool(name = "stop_task", description = "当用户要求停止当前聊天的定时任务时使用。"
            + "只有一个启用任务时可以省略任务 ID，有多个时按工具返回的候选任务确认。"
            + "根据工具结果告诉用户是否已停止。")
    public ToolResultBlock stopTask(
            RuntimeContext context,
            @ToolParam(name = "task_id", description = "要停止的定时任务 ID。未明确指定时可以省略",
                    required = false) String taskId) {
        ChatTarget target = context == null ? null : context.get(ChatTarget.class);
        if (target == null) {
            return ToolResultBlock.error("当前上下文缺少会话目标，无法停止定时任务。");
        }
        if (taskId == null || taskId.isBlank()) {
            var candidates = scheduler.list().stream()
                    .filter(task -> task.botId().equals(target.botId()) && task.chatId().equals(target.chatId()))
                    .toList();
            if (candidates.isEmpty()) {
                return ToolResultBlock.error("当前聊天没有启用的定时任务。");
            }
            if (candidates.size() > 1) {
                String choices = candidates.stream()
                        .map(task -> task.taskId() + "（" + task.instruction() + "）")
                        .collect(Collectors.joining("\n"));
                return ToolResultBlock.error("当前聊天有多个启用的定时任务，请指定任务 ID。\n" + choices);
            }
            taskId = candidates.getFirst().taskId();
        }

        String id = taskId.strip();
        try {
            if (!scheduler.stopForChat(id, target.botId(), target.chatId())) {
                return ToolResultBlock.error("当前聊天中找不到该 ID 的启用任务，任务可能已停止。");
            }
        } catch (RuntimeException e) {
            log.error("定时任务停用状态落盘失败 taskId={}", id, e);
            return ToolResultBlock.error("保存停用状态失败，定时任务仍然启用。");
        }
        return ToolResultBlock.success("已停止定时任务 " + id + "。后续不会再触发，已开始的这次执行可以跑完。");
    }

    @Tool(name = "list_tasks", readOnly = true,
            description = "查询当前飞书聊天中已启用的定时任务列表，返回任务 ID、cron 表达式、时区和指令内容。")
    public ToolResultBlock listTasks(RuntimeContext context) {
        ChatTarget target = context == null ? null : context.get(ChatTarget.class);
        if (target == null) {
            return ToolResultBlock.error("当前上下文缺少会话目标，无法查询定时任务。");
        }
        var activeTasks = scheduler.list().stream()
                .filter(task -> task.botId().equals(target.botId()) && task.chatId().equals(target.chatId()))
                .toList();
        StringBuilder out = new StringBuilder();
        if (observationService != null) {
            out.append(observationService.statusSummary(target.chatId())).append("\n\n");
        }
        if (activeTasks.isEmpty()) {
            out.append("自定义 Cron 定时任务：当前聊天暂无自定义任务。");
            return ToolResultBlock.success(out.toString());
        }
        String summary = activeTasks.stream()
                .map(t -> "- " + t.taskId() + "｜cron=`" + t.cron() + "`（" + t.zoneId() + "）｜" + t.instruction())
                .collect(Collectors.joining("\n"));
        out.append("自定义 Cron 定时任务（共 ").append(activeTasks.size()).append(" 个）：\n").append(summary);
        return ToolResultBlock.success(out.toString());
    }
}

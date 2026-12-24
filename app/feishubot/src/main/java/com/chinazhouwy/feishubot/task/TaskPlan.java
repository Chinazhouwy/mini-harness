package com.chinazhouwy.feishubot.task;

import java.time.LocalDateTime;

/** 定时计划；nextTime 为 UTC 时间。 */
public record TaskPlan(
        String id,
        String taskType,
        String taskParams,
        Integer maxExecuteCount,
        String cron,
        String zoneId,
        LocalDateTime nextTime) {
}

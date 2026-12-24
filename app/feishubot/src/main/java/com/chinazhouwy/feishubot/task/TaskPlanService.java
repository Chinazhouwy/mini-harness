package com.chinazhouwy.feishubot.task;

import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** 定时计划服务：按 Spring 六段 cron 与时区生成任务。 */
@Service
public class TaskPlanService {

    private final TaskPlanMapper mapper;
    private final TaskJobService jobService;

    public TaskPlanService(TaskPlanMapper mapper, TaskJobService jobService) {
        this.mapper = mapper;
        this.jobService = jobService;
    }

    /** 创建计划，首次执行时间按数据库 UTC 时钟计算。 */
    @Transactional
    public String create(String taskType, String taskParams, Integer maxExecuteCount,
                         String cron, String zoneId) {
        if (taskType == null || taskType.isBlank()) {
            throw new IllegalArgumentException("taskType 不能为空");
        }
        if (maxExecuteCount != null && maxExecuteCount <= 0) {
            throw new IllegalArgumentException("maxExecuteCount 必须为正数: " + maxExecuteCount);
        }
        CronExpression expression = CronExpression.parse(cron);
        if (zoneId == null || zoneId.isBlank()) {
            throw new IllegalArgumentException("zoneId 不能为空");
        }
        ZoneId zone = ZoneId.of(zoneId);
        LocalDateTime nowUtc = mapper.selectNowUtc();
        String id = UUID.randomUUID().toString();
        mapper.insert(new TaskPlan(id, taskType, taskParams, maxExecuteCount, cron, zone.getId(),
                nextTime(expression, zone, nowUtc)));
        return id;
    }

    /**
     * 生成窗口内到期的任务并推进下次时间。
     * 同一事务内按数据库 UTC 时钟推进，停机错过的多轮只补一次。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void generate(int limit, long windowMillis) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正数: " + limit);
        }
        if (windowMillis < 0) {
            throw new IllegalArgumentException("windowMillis 不能为负: " + windowMillis);
        }
        List<TaskPlan> plans = mapper.lockDue(limit, windowMillis);
        if (plans.isEmpty()) {
            return;
        }
        LocalDateTime nowUtc = mapper.selectNowUtc();
        for (TaskPlan plan : plans) {
            jobService.submit(plan.taskType(), plan.taskParams(), plan.maxExecuteCount(), plan.nextTime());
            // 已过期的从当前时间推进以跳过停机期间错过的轮次；窗口内未到期的从其计划时间推进
            LocalDateTime baseUtc = plan.nextTime().isAfter(nowUtc) ? plan.nextTime() : nowUtc;
            LocalDateTime nextUtc = nextTime(CronExpression.parse(plan.cron()),
                    ZoneId.of(plan.zoneId()), baseUtc);
            mapper.updateNextTime(plan.id(), nextUtc);
        }
    }

    /** 按指定时区求严格晚于 baseUtc 的下一次触发时间，并转回 UTC。 */
    private static LocalDateTime nextTime(CronExpression cron, ZoneId zone, LocalDateTime baseUtc) {
        var nextLocal = cron.next(baseUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone));
        if (nextLocal == null) {
            throw new IllegalStateException("cron 无法计算下次执行时间: " + cron);
        }
        return nextLocal.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}

package com.chinazhouwy.feishubot.task;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

/** 调度持久层，短事务；时钟全部由数据库 UTC_TIMESTAMP(3) 提供。 */
@Service
public class TaskJobService {

    private final TaskJobMapper mapper;
    private final long leaseMillis;
    private final long retryDelayMillis;
    private final Integer defaultMaxExecuteCount;

    public TaskJobService(TaskJobMapper mapper,
                          @Value("${miniharness.task.lease-millis:30000}") long leaseMillis,
                          @Value("${miniharness.task.retry-delay-millis:1000}") long retryDelayMillis,
                          @Value("${miniharness.task.default-max-execute-count:#{null}}") Integer defaultMaxExecuteCount) {
        if (leaseMillis <= 0) {
            throw new IllegalArgumentException("lease-millis 必须为正数: " + leaseMillis);
        }
        if (retryDelayMillis < 0) {
            throw new IllegalArgumentException("retry-delay-millis 不能为负: " + retryDelayMillis);
        }
        if (defaultMaxExecuteCount != null && defaultMaxExecuteCount <= 0) {
            throw new IllegalArgumentException("default-max-execute-count 必须为正数: " + defaultMaxExecuteCount);
        }
        this.mapper = mapper;
        this.leaseMillis = leaseMillis;
        this.retryDelayMillis = retryDelayMillis;
        this.defaultMaxExecuteCount = defaultMaxExecuteCount;
    }

    /** 提交任务；maxExecuteCount 优先级：显式入参(正数) > 应用可空默认(正数) > 数据库 DEFAULT。 */
    @Transactional
    public String submit(String taskType, String taskParams, Integer maxExecuteCount, LocalDateTime nextTime) {
        if (maxExecuteCount != null && maxExecuteCount <= 0) {
            throw new IllegalArgumentException("maxExecuteCount 必须为正数: " + maxExecuteCount);
        }
        String id = UUID.randomUUID().toString();
        Integer max = maxExecuteCount != null ? maxExecuteCount : defaultMaxExecuteCount;
        mapper.insert(id, taskType, taskParams, max, nextTime);
        return id;
    }

    /**
     * 领取一个任务：先过期 RUNNING 再到期 WAITING，均 SKIP LOCKED。
     * 使用 READ_COMMITTED 避免 RR 下的间隙锁，返回含新任期快照。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskJob getTask(String workerId) {
        // TODO: 后续优化，这里的获取任务的策略
        String id = getNextTask();
        if (id == null) {
            return null;
        }
        mapper.claimUpdate(id, workerId, leaseMillis);
        return mapper.selectSnapshot(id);
    }

    private String getNextTask() {
        String id = mapper.lockExpiredRunning();
        if (id == null) {
            id = mapper.lockDueWaiting();
        }
        return id;
    }

    @Transactional
    public boolean renew(TaskJob job) {
        return mapper.renew(job.id(), job.workerId(), job.fencingToken(), leaseMillis) == 1;
    }

    /** 回写：SUCCESS/FAILED 直接映射，RETRY 映射为 WAITING，耗尽由独立扫描处理。 */
    @Transactional
    public boolean finish(TaskJob job, TaskHandler.TaskResult result) {
        String status = switch (result) {
            case SUCCESS -> "SUCCESS";
            case FAILED -> "FAILED";
            case RETRY -> "WAITING";
        };
        return mapper.finish(job, status, retryDelayMillis) == 1;
    }

    @Transactional
    public int failExhausted(int limit) {
        return mapper.failExhaustedWaiting(limit) + mapper.failExhaustedExpired(limit);
    }
}

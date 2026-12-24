package com.chinazhouwy.feishubot.task;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 调度持久层，短事务；时钟全部由数据库 UTC_TIMESTAMP(3) 提供。 */
@Service
public class TaskJobService {

    /** 预留到点后的小幅宽限，实际预留时长仍受 leaseMillis 上限约束。 */
    private static final long PREFETCH_GRACE_MILLIS = 1000L;

    private final TaskJobMapper mapper;
    private final long leaseMillis;
    private final long executionTimeoutMillis;
    private final long retryDelayMillis;
    private final Integer defaultMaxExecuteCount;

    public TaskJobService(TaskJobMapper mapper,
                          @Value("${miniharness.task.lease-millis:30000}") long leaseMillis,
                          @Value("${miniharness.task.execution-timeout-millis:300000}") long executionTimeoutMillis,
                          @Value("${miniharness.task.retry-delay-millis:1000}") long retryDelayMillis,
                          @Value("${miniharness.task.default-max-execute-count:#{null}}") Integer defaultMaxExecuteCount) {
        if (leaseMillis <= 0) {
            throw new IllegalArgumentException("lease-millis 必须为正数: " + leaseMillis);
        }
        if (executionTimeoutMillis <= 0) {
            throw new IllegalArgumentException("execution-timeout-millis 必须为正数: " + executionTimeoutMillis);
        }
        if (retryDelayMillis < 0) {
            throw new IllegalArgumentException("retry-delay-millis 不能为负: " + retryDelayMillis);
        }
        if (defaultMaxExecuteCount != null && defaultMaxExecuteCount <= 0) {
            throw new IllegalArgumentException("default-max-execute-count 必须为正数: " + defaultMaxExecuteCount);
        }
        this.mapper = mapper;
        this.leaseMillis = leaseMillis;
        this.executionTimeoutMillis = executionTimeoutMillis;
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

    /** 领取一个任务：委托批量领取。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskJob getTask(String workerId) {
        List<TaskJob> jobs = getTasks(workerId, 1);
        return jobs.isEmpty() ? null : jobs.get(0);
    }

    /**
     * 批量领取：先过期 RUNNING，再到期 WAITING 补齐。
     * 同一短事务内按 LIMIT SKIP LOCKED 锁行、批量更新并读取任期快照。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<TaskJob> getTasks(String workerId, int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正数: " + limit);
        }
        List<String> ids = new ArrayList<>(mapper.lockExpiredRunningBatch(limit));
        if (ids.size() < limit) {
            ids.addAll(mapper.lockDueWaitingBatch(workerId, limit - ids.size()));
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        mapper.claimBatch(ids, workerId, leaseMillis, executionTimeoutMillis);
        return mapper.selectSnapshots(ids);
    }

    /**
     * 预留窗口内的未来任务：只复用 WAITING 的 worker_id/lease_expires_time，
     * 不增加任期或执行次数；单机有效预留总数不超过 limit。
     * 返回本机最近一个未来预留距数据库当前时间的毫秒数，无则 null。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long prefetch(String workerId, int limit, long windowMillis) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正数: " + limit);
        }
        if (windowMillis < 0) {
            throw new IllegalArgumentException("windowMillis 不能为负: " + windowMillis);
        }
        int available = limit - mapper.countActiveReserved(workerId);
        if (available > 0 && windowMillis > 0) {
            List<String> ids = mapper.lockPrefetchable(windowMillis, available);
            if (!ids.isEmpty()) {
                mapper.reserveBatch(ids, workerId, leaseMillis, PREFETCH_GRACE_MILLIS);
            }
        }
        return mapper.selectNearestReservedDelayMillis(workerId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean renew(TaskJob job) {
        return renewBatch(List.of(job)).isEmpty();
    }

    /**
     * 批量续租，返回续租失效的任务快照；空列表直接跳过。
     * 全部更新成功只执行一条 UPDATE；数量不足时同事务查询仍有效的快照，
     * 按 id/worker/任期精确比对，避免同 id 新旧任期混淆。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<TaskJob> renewBatch(List<TaskJob> jobs) {
        if (jobs.isEmpty()) {
            return List.of();
        }
        if (mapper.renewBatch(jobs, leaseMillis) == jobs.size()) {
            return List.of();
        }
        Set<TaskJobMapper.LeaseKey> valid = mapper.selectRenewable(jobs);
        return jobs.stream()
                .filter(job -> !valid.contains(new TaskJobMapper.LeaseKey(job.id(), job.workerId(), job.fencingToken())))
                .toList();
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

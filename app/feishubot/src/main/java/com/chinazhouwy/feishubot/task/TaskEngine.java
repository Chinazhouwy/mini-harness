package com.chinazhouwy.feishubot.task;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/** 调度本实例的任务领取、执行、续租和结果回写。 */
@Component
@ConditionalOnProperty(prefix = "miniharness.task", name = "enabled", havingValue = "true")
public class TaskEngine {

    private static final Logger log = LoggerFactory.getLogger(TaskEngine.class);

    // 在短事务中领取任务、续租和更新状态。
    private final TaskJobService service;
    // 按任务类型查找业务处理器，启动时完成注册。
    private final Map<String, TaskHandler> handlers = new HashMap<>();
    // 待续租的任务快照包含任期号，旧线程结束时不会移除新任期的快照。
    private final Set<TaskJob> active = ConcurrentHashMap.newKeySet();
    // 本实例可用的执行名额，领取前占用，执行结束后归还。
    private final Semaphore permits;
    // 每个任务使用一个虚拟线程执行。
    private final ExecutorService workers;
    // 每轮轮询最多领取的任务数。
    private final int batchSize;
    // 每轮扫描对等待中和租约已过期的任务分别应用此上限。
    private final int scanLimit;
    // 当前执行实例的标识，未配置时在启动时生成。
    private final String workerId;

    /** 校验调度参数并注册处理器，每种任务类型只能对应一个处理器。 */
    public TaskEngine(TaskJobService service, List<TaskHandler> handlerList,
                      @Value("${miniharness.task.concurrency:5}") int concurrency,
                      @Value("${miniharness.task.batch-size:20}") int batchSize,
                      @Value("${miniharness.task.scan-limit:100}") int scanLimit,
                      @Value("${miniharness.task.heartbeat-interval-millis:10000}") long heartbeatIntervalMillis,
                      @Value("${miniharness.task.lease-millis:30000}") long leaseMillis,
                      @Value("${miniharness.task.worker-id:}") String workerId) {
        if (handlerList.isEmpty()) {
            throw new IllegalArgumentException("handlerList 不能为空");
        }
        if (concurrency <= 0 || batchSize <= 0 || scanLimit <= 0) {
            throw new IllegalArgumentException("concurrency/batchSize/scanLimit 必须为正数");
        }
        if (heartbeatIntervalMillis <= 0 || heartbeatIntervalMillis >= leaseMillis) {
            throw new IllegalArgumentException("heartbeat-interval-millis 必须大于0且小于 lease-millis");
        }
        this.service = service;
        for (TaskHandler h : handlerList) {
            if (handlers.putIfAbsent(h.taskType(), h) != null) {
                throw new IllegalArgumentException("重复的处理器 taskType: " + h.taskType());
            }
        }
        this.permits = new Semaphore(concurrency);
        this.batchSize = batchSize;
        this.scanLimit = scanLimit;
        this.workerId = workerId.isBlank()
                ? "worker-" + UUID.randomUUID()
                : workerId;
        this.workers = Executors.newVirtualThreadPerTaskExecutor();
    }

    /** 先取得本地执行名额再领取任务，避免任务排队时消耗租约。 */
    @Scheduled(fixedDelayString = "${miniharness.task.poll-interval-millis:1000}")
    public void poll() {
        for (int i = 0; i < batchSize; i++) {
            if (!permits.tryAcquire()) {
                return;
            }
            TaskJob job;
            try {
                // 获取任务
                job = service.getTask(workerId);
            } catch (RuntimeException e) {
                permits.release();
                log.error("领取异常", e);
                return;
            }
            if (job == null) {
                permits.release();
                return;
            }
            active.add(job);
            try {
                workers.execute(() -> execute(job));
            } catch (RuntimeException e) {
                active.remove(job);
                permits.release();
                throw e;
            }
        }
    }

    /** 在领取事务外调用业务处理器。缺少处理器时标记失败，处理器抛出异常时请求重试。 */
    private void execute(TaskJob job) {
        try {
            TaskHandler handler = handlers.get(job.taskType());
            TaskHandler.TaskResult result;
            if (handler == null) {
                log.warn("无处理器 taskType={} id={}", job.taskType(), job.id());
                result = TaskHandler.TaskResult.FAILED;
            } else {
                try {
                    result = handler.handle(job);
                } catch (Exception e) {
                    log.error("任务执行失败 id={} token={}", job.id(), job.fencingToken(), e);
                    result = TaskHandler.TaskResult.RETRY;
                }
            }
            writeBack(job, result);
        } finally {
            active.remove(job);
            permits.release();
        }
    }

    /** 仅在当前任期和租约仍有效时回写结果。回写异常时记录日志，留待租约过期后处理。 */
    private void writeBack(TaskJob job, TaskHandler.TaskResult result) {
        try {
            if (!service.finish(job, result)) {
                log.warn("回写被拒(租约失效或任期过期) id={} token={} result={}",
                        job.id(), job.fencingToken(), result);
            }
        } catch (RuntimeException e) {
            log.error("回写异常 id={} token={} result={}", job.id(), job.fencingToken(), result, e);
        }
    }

    /** 逐个续租。明确被拒时移出续租集合，发生异常时保留到下一轮再试。 */
    @Scheduled(fixedDelayString = "${miniharness.task.heartbeat-interval-millis:10000}")
    public void heartbeat() {
        for (TaskJob job : active) {
            try {
                if (!service.renew(job)) {
                    active.remove(job);
                }
            } catch (RuntimeException e) {
                log.error("续租异常 id={} token={}", job.id(), job.fencingToken(), e);
            }
        }
    }

    /** 将次数耗尽且已到期的等待任务或租约已过期的运行任务标记为失败。 */
    @Scheduled(fixedDelayString = "${miniharness.task.scan-interval-millis:5000}")
    public void scanExhausted() {
        int n = service.failExhausted(scanLimit);
        if (n > 0) {
            log.info("耗尽扫描转FAILED {} 条", n);
        }
    }

    /** 应用关闭时尝试中断执行中的任务，并清空本地续租集合。 */
    @PreDestroy
    public void shutdown() {
        workers.shutdownNow();
        active.clear();
    }
}

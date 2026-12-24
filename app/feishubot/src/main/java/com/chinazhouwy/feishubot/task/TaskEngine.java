package com.chinazhouwy.feishubot.task;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 调度本实例的任务领取、执行、续租和结果回写。 */
@Component
@ConditionalOnProperty(prefix = "miniharness.task", name = "enabled", havingValue = "true")
public class TaskEngine {

    private static final Logger log = LoggerFactory.getLogger(TaskEngine.class);

    // 在短事务中领取任务、续租和更新状态。
    private final TaskJobService service;
    // 按计划生成待执行的未来任务。
    private final TaskPlanService plans;
    // 按任务类型查找业务处理器，启动时完成注册。
    private final Map<String, TaskHandler> handlers = new HashMap<>();
    // 待续租的任务快照包含任期号，旧线程结束时不会移除新任期的快照。
    private final Set<TaskJob> active = ConcurrentHashMap.newKeySet();
    // 本实例可用的执行名额，提交前占用，执行结束后归还。
    private final Semaphore permits;
    // 每个任务使用一个虚拟线程执行。
    private final ExecutorService workers;
    // 每轮轮询最多领取的任务数。
    private final int batchSize;
    // 每轮扫描对等待中和租约已过期的任务分别应用此上限。
    private final int scanLimit;
    // 当前执行实例的标识，未配置时在启动时生成。
    private final String workerId;
    // 未来任务的预留窗口毫秒数，0 表示关闭预留。
    private final long prefetchMillis;
    // 单个本地定时器，在最近一次未来任务到期时唤醒批量领取。
    private final ScheduledExecutorService scheduler;
    private ScheduledFuture<?> wakeupFuture;

    /** 校验调度参数并注册处理器，每种任务类型只能对应一个处理器。 */
    public TaskEngine(TaskJobService service, List<TaskHandler> handlerList,
                      @Value("${miniharness.task.concurrency:5}") int concurrency,
                      @Value("${miniharness.task.batch-size:20}") int batchSize,
                      @Value("${miniharness.task.scan-limit:100}") int scanLimit,
                      @Value("${miniharness.task.heartbeat-interval-millis:10000}") long heartbeatIntervalMillis,
                      @Value("${miniharness.task.lease-millis:30000}") long leaseMillis,
                      @Value("${miniharness.task.worker-id:}") String workerId,
                      TaskPlanService plans,
                      @Value("${miniharness.task.prefetch-millis:30000}") long prefetchMillis) {
        if (handlerList.isEmpty()) {
            throw new IllegalArgumentException("handlerList 不能为空");
        }
        if (concurrency <= 0 || batchSize <= 0 || scanLimit <= 0) {
            throw new IllegalArgumentException("concurrency/batchSize/scanLimit 必须为正数");
        }
        if (heartbeatIntervalMillis <= 0 || heartbeatIntervalMillis >= leaseMillis) {
            throw new IllegalArgumentException("heartbeat-interval-millis 必须大于0且小于 lease-millis");
        }
        if (prefetchMillis < 0) {
            throw new IllegalArgumentException("prefetch-millis 不能为负数");
        }
        if (plans == null) {
            throw new IllegalArgumentException("plans 不能为空");
        }
        this.service = service;
        this.plans = plans;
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
        this.prefetchMillis = prefetchMillis;
        this.workers = Executors.newVirtualThreadPerTaskExecutor();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("task-engine-wakeup").factory());
    }

    /** 同步生成计划，批量领取并执行到期任务，再预留未来任务并安排本地唤醒。 */
    @Scheduled(fixedDelayString = "${miniharness.task.poll-interval-millis:1000}")
    public synchronized void poll() {
        if (scheduler.isShutdown()) {
            return;
        }
        try {
            plans.generate(scanLimit, prefetchMillis);
        } catch (RuntimeException e) {
            log.error("生成任务计划异常", e);
        }
        claimAndExecute();
        if (prefetchMillis > 0) {
            scheduleWakeup(service.prefetch(workerId, batchSize, prefetchMillis));
        }
    }

    /** poll 串行领取，期间其他线程只会归还名额。仅为实际领到的任务占用名额。 */
    private void claimAndExecute() {
        int limit = Math.min(batchSize, permits.availablePermits());
        if (limit == 0) {
            return;
        }
        for (TaskJob job : service.getTasks(workerId, limit)) {
            permits.acquireUninterruptibly();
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

    /** 仅保留最近一次未来唤醒。即使提前醒来，领取 SQL 仍会校验数据库时间。 */
    private void scheduleWakeup(Long delayMillis) {
        if (delayMillis == null) {
            return;
        }
        if (wakeupFuture != null) {
            long remaining = wakeupFuture.getDelay(TimeUnit.MILLISECONDS);
            if (remaining > 0 && remaining <= delayMillis) {
                return;
            }
            wakeupFuture.cancel(false);
        }
        wakeupFuture = scheduler.schedule(() -> {
            try {
                poll();
            } catch (RuntimeException e) {
                log.error("定时唤醒执行异常", e);
            }
        }, delayMillis, TimeUnit.MILLISECONDS);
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

    /** 对 active 快照批量续租。明确失效的旧快照移出，异常时全部保留到下一轮再试。 */
    @Scheduled(fixedDelayString = "${miniharness.task.heartbeat-interval-millis:10000}")
    public void heartbeat() {
        List<TaskJob> snapshot = new ArrayList<>(active);
        if (snapshot.isEmpty()) {
            return;
        }
        try {
            for (TaskJob failed : service.renewBatch(snapshot)) {
                active.remove(failed);
            }
        } catch (RuntimeException e) {
            log.error("批量续租异常 count={}", snapshot.size(), e);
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

    /** 应用关闭时停止定时唤醒、中断执行中的任务，并清空本地续租集合。 */
    @PreDestroy
    public synchronized void shutdown() {
        scheduler.shutdownNow();
        workers.shutdownNow();
        active.clear();
    }
}

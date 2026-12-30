package com.chinazhouwy.feishubot.schedule;

import com.chinazhouwy.feishubot.ProjectPaths;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 基于 SQLite 持久化的进程内定时任务调度器。
 * 使用 {@link ReentrantLock} 替代 synchronized（避免虚拟线程 pinning），重启后自动重建启用任务的 CronTrigger。
 */
@Component
public class BotTaskScheduler implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(BotTaskScheduler.class);

    private final ScheduledTaskStore store;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<String, SchedTask> tasks = new LinkedHashMap<>();
    private final Map<String, Registration> active = new LinkedHashMap<>();
    private volatile Consumer<SchedTask> defaultExecutor;

    @Autowired
    public BotTaskScheduler(SqliteDatabase db) {
        this(db, ProjectPaths.home().resolve("data/feishubot/scheduled-tasks.json"));
    }

    public BotTaskScheduler(SqliteDatabase db, Path legacyJsonFile) {
        this.store = new ScheduledTaskStore(db, legacyJsonFile);
        for (SchedTask task : store.load()) {
            if (tasks.putIfAbsent(task.taskId(), task) != null) {
                throw new IllegalStateException("任务 ID 重复 " + task.taskId());
            }
        }
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("feishu-task-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        scheduler.initialize();
    }

    /** 绑定统一的定时任务执行回调，解耦无状态 ScheduleTaskTool 与 AiReplyService 的循环依赖。 */
    public void bindExecutor(Consumer<SchedTask> executor) {
        this.defaultExecutor = Objects.requireNonNull(executor, "executor 不能为空");
    }

    public void restore() {
        Consumer<SchedTask> exec = this.defaultExecutor;
        if (exec == null) {
            throw new IllegalStateException("尚未通过 bindExecutor 绑定定时任务执行器");
        }
        restore(exec);
    }

    public void restore(Consumer<SchedTask> execute) {
        this.defaultExecutor = Objects.requireNonNull(execute, "execute 不能为空");
        lock.lock();
        try {
            for (SchedTask task : tasks.values()) {
                if (task.enabled() && !active.containsKey(task.taskId())) {
                    try {
                        active.put(task.taskId(), schedule(task, () -> execute.accept(task)));
                    } catch (IllegalArgumentException e) {
                        log.warn("跳过无法注册的定时任务 {}", task.taskId(), e);
                    }
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public void register(SchedTask task) {
        Consumer<SchedTask> exec = this.defaultExecutor;
        if (exec == null) {
            throw new IllegalStateException("尚未绑定定时任务执行器");
        }
        register(task, () -> exec.accept(task));
    }

    public void register(SchedTask task, Runnable action) {
        lock.lock();
        try {
            if (closed.get()) throw new IllegalStateException("调度器已关闭");
            if (tasks.containsKey(task.taskId())) {
                throw new IllegalArgumentException("定时任务已存在 " + task.taskId());
            }
            if (!task.enabled()) {
                throw new IllegalArgumentException("新注册的定时任务必须启用");
            }
            var registration = schedule(task, action);
            try {
                store.upsert(task);
                tasks.put(task.taskId(), task);
            } catch (RuntimeException e) {
                registration.future().cancel(false);
                throw e;
            }
            active.put(task.taskId(), registration);
        } finally {
            lock.unlock();
        }
    }

    private Registration schedule(SchedTask task, Runnable action) {
        var trigger = new CronTrigger(task.cron(), task.zoneId());
        Object token = new Object();
        var future = scheduler.schedule(() -> {
            if (isActive(task.taskId(), token)) {
                action.run();
            }
        }, trigger);
        if (future == null) {
            throw new IllegalArgumentException("定时任务没有下一次触发时间 " + task.taskId());
        }
        return new Registration(future, token);
    }

    private boolean isActive(String taskId, Object token) {
        lock.lock();
        try {
            Registration registration = active.get(taskId);
            return registration != null && registration.token() == token;
        } finally {
            lock.unlock();
        }
    }

    public boolean stop(String taskId) {
        lock.lock();
        try {
            SchedTask task = tasks.get(taskId);
            if (task == null || !task.enabled()) {
                return false;
            }
            SchedTask disabled = task.disabled();
            store.upsert(disabled);
            tasks.put(taskId, disabled);
            var registration = active.remove(taskId);
            if (registration != null) {
                registration.future().cancel(false);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    boolean stopForChat(String taskId, String botId, String chatId) {
        lock.lock();
        try {
            SchedTask task = tasks.get(taskId);
            return task != null && task.botId().equals(botId) && task.chatId().equals(chatId) && stop(taskId);
        } finally {
            lock.unlock();
        }
    }

    public List<SchedTask> list() {
        lock.lock();
        try {
            return active.keySet().stream().map(tasks::get).toList();
        } finally {
            lock.unlock();
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        lock.lock();
        try {
            active.values().forEach(registration -> registration.future().cancel(false));
            active.clear();
            tasks.clear();
        } finally {
            lock.unlock();
        }
        scheduler.shutdown();
    }

    private record Registration(ScheduledFuture<?> future, Object token) {}
}

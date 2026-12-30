package com.chinazhouwy.feishubot.bot;

import io.agentscope.harness.agent.gateway.LocalSessionTurnGate;
import io.agentscope.harness.agent.gateway.TurnLease;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 同会话串行排队协调器：底层直接复用 AgentScope 2.1 {@link LocalSessionTurnGate} 公平信号量，
 * 叠加单会话排队上限、等待超时保护与停机拒入，防止慢模型阻塞时虚拟线程无限堆积。
 */
@Component
public final class SessionTurnCoordinator implements AutoCloseable {
    private final LocalSessionTurnGate turnGate = new LocalSessionTurnGate();
    private final ConcurrentHashMap<String, AtomicInteger> inFlightAndQueued = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timeoutTimer;
    private final int maxPendingPerSession;
    private final Duration acquireTimeout;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    @Autowired
    public SessionTurnCoordinator(
            @Value("${feishu.turn.max-pending-per-session:4}") int maxPendingPerSession,
            @Value("${feishu.turn.acquire-timeout-ms:90000}") long acquireTimeoutMs) {
        this(maxPendingPerSession, Duration.ofMillis(Math.max(100L, acquireTimeoutMs)));
    }

    public SessionTurnCoordinator(int maxPendingPerSession, Duration acquireTimeout) {
        this.maxPendingPerSession = Math.max(1, maxPendingPerSession);
        this.acquireTimeout = acquireTimeout;
        this.timeoutTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = Thread.ofPlatform().daemon(true).name("feishu-turn-timeout").unstarted(r);
            return t;
        });
    }

    public AcquireResult acquire(String sessionKey) {
        if (shuttingDown.get()) {
            return new AcquireResult.ShuttingDown();
        }
        int total = incrementPending(sessionKey);
        if (total > maxPendingPerSession) {
            decrementPending(sessionKey);
            return new AcquireResult.QueueFull(total - 1);
        }

        Thread waiter = Thread.currentThread();
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        long startNanos = System.nanoTime();
        ScheduledFuture<?> guard = timeoutTimer.schedule(() -> {
            if (done.compareAndSet(false, true)) {
                timedOut.set(true);
                waiter.interrupt();
            }
        }, acquireTimeout.toMillis(), TimeUnit.MILLISECONDS);

        try {
            TurnLease rawLease = turnGate.acquire(sessionKey);
            if (!done.compareAndSet(false, true)) {
                // 极小窗口内刚好超时与获取竞态：释放租约并按超时返回。
                rawLease.close();
                decrementPending(sessionKey);
                Thread.interrupted();
                return new AcquireResult.TimedOut(Duration.ofNanos(System.nanoTime() - startNanos));
            }
            guard.cancel(false);
            AtomicBoolean released = new AtomicBoolean(false);
            TurnLease wrapped = () -> {
                if (released.compareAndSet(false, true)) {
                    try {
                        rawLease.close();
                    } finally {
                        decrementPending(sessionKey);
                    }
                }
            };
            return new AcquireResult.Acquired(wrapped);
        } catch (InterruptedException e) {
            guard.cancel(false);
            decrementPending(sessionKey);
            if (timedOut.get()) {
                // 清除仅由超时守卫触发的中断标记，不污染当前线程后续收尾。
                Thread.interrupted();
                return new AcquireResult.TimedOut(Duration.ofNanos(System.nanoTime() - startNanos));
            }
            Thread.currentThread().interrupt();
            return new AcquireResult.ShuttingDown();
        }
    }

    public boolean isRunning(String sessionKey) {
        return turnGate.isRunning(sessionKey);
    }

    public int pendingCount(String sessionKey) {
        AtomicInteger counter = inFlightAndQueued.get(sessionKey);
        return counter == null ? 0 : counter.get();
    }

    public void beginShutdown() {
        shuttingDown.set(true);
    }

    @PreDestroy
    @Override
    public void close() {
        shuttingDown.set(true);
        timeoutTimer.shutdownNow();
    }

    private int incrementPending(String key) {
        int[] current = new int[1];
        inFlightAndQueued.compute(key, (k, existing) -> {
            AtomicInteger counter = existing != null ? existing : new AtomicInteger();
            current[0] = counter.incrementAndGet();
            return counter;
        });
        return current[0];
    }

    private void decrementPending(String key) {
        inFlightAndQueued.computeIfPresent(key, (k, existing) ->
                existing.decrementAndGet() <= 0 ? null : existing);
    }

    public sealed interface AcquireResult
            permits AcquireResult.Acquired, AcquireResult.QueueFull, AcquireResult.TimedOut, AcquireResult.ShuttingDown {
        record Acquired(TurnLease lease) implements AcquireResult {}
        record QueueFull(int pending) implements AcquireResult {}
        record TimedOut(Duration waited) implements AcquireResult {}
        record ShuttingDown() implements AcquireResult {}
    }
}

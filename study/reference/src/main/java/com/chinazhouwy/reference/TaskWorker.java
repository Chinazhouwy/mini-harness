package com.chinazhouwy.reference;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;

@Component
public final class TaskWorker {
    private static final Logger log=LoggerFactory.getLogger(TaskWorker.class);
    private final WorkQueue queue;
    private final BotAgents agents;
    private final ExecutorService workers=Executors.newFixedThreadPool(3);
    private final Semaphore permits=new Semaphore(3);
    private final ConcurrentMap<String,WorkQueue.Run> active=new ConcurrentHashMap<>();

    public TaskWorker(WorkQueue queue,BotAgents agents) {
        this.queue=queue;
        this.agents=agents;
    }

    @Scheduled(fixedDelay=1500)
    public void trigger() { queue.fireDue(); }

    @Scheduled(fixedDelay=1000)
    public void notifyUsers() { queue.publish(); }

    @Scheduled(fixedDelay=10000)
    public void heartbeat() {
        for (var r:active.values()) {
            if (!queue.renew(r)) active.remove(r.id(),r);
        }
    }

    @Scheduled(fixedDelay=500)
    public void poll() {
        while(permits.tryAcquire()) {
            boolean handedOff=false;
            try {
                var r=queue.claim();
                if(r==null) return;
                active.put(r.id(),r);
                workers.execute(()->process(r));
                handedOff=true;
            } finally {
                if(!handedOff) permits.release();
            }
        }
    }

    private void process(WorkQueue.Run r) {
        try {
            if(r.attempts()>3) {
                queue.failure(r,"多次异常中断，请检查后手动重试",false);
                return;
            }
            queue.finish(r, agents.execute(r));
        } catch (RuntimeException e) {
            Throwable cause=e;
            while(cause.getCause()!=null && cause.getCause()!=cause) cause=cause.getCause();
            String reason=cause.getClass().getSimpleName();
            log.error("任务失败 run={} epoch={} cause={}",r.id(),r.epoch(),reason);
            queue.failure(r,"处理失败 · "+reason,cause instanceof java.io.IOException
                    || cause instanceof TimeoutException || cause instanceof org.springframework.dao.TransientDataAccessException);
        } finally {
            active.remove(r.id(),r);
            permits.release();
        }
    }

    @PreDestroy
    public void shutdown() throws InterruptedException {
        workers.shutdown();
        if (!workers.awaitTermination(25,TimeUnit.SECONDS)) workers.shutdownNow();
    }
}

package com.campusfood.messaging.service;

import com.campusfood.messaging.OutboxSettings;
import com.campusfood.messaging.mapper.OutboxMapper;
import com.campusfood.messaging.mapper.OutboxMapper.Backlog;
import com.campusfood.messaging.mapper.OutboxMapper.Job;
import com.campusfood.messaging.model.Events;
import com.campusfood.messaging.model.OutboxStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@EnableConfigurationProperties(OutboxSettings.class)
@ConditionalOnProperty(name = "campusfood.messaging.jobs-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final String PREFIX = "campusfood.outbox.";
    private final OutboxMapper mapper;
    private final TransactionTemplate tx;
    private final RocketPublisher publisher;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final OutboxSettings settings;
    private final ScheduledThreadPoolExecutor scanner;
    private final ThreadPoolExecutor senders;
    private final Semaphore slots;
    private volatile Backlog backlog = new Backlog(0, 0, 0, 0);
    // 以下调度状态仅在 synchronized 方法中访问，投递和数据库操作均不持有这个锁。
    private boolean scheduled;
    private boolean stopped;
    private int failures;
    private long resumeAt = System.nanoTime();

    public OutboxRelay(OutboxMapper mapper, PlatformTransactionManager manager, RocketPublisher publisher, ObjectMapper json,
                       MeterRegistry meters, OutboxSettings settings) {
        this.mapper = mapper;
        this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.publisher = publisher;
        this.json = json;
        this.meters = meters;
        this.settings = settings;
        slots = new Semaphore(settings.maximumPoolSize());
        // 一个待执行的扫描任务和一个独立的低频采样任务，避免聚合查询延迟投递。
        scanner = new ScheduledThreadPoolExecutor(2, Thread.ofPlatform().name("outbox-scanner-", 1).factory());
        scanner.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        // 普通线程池先入队再扩容。已预留的任务数超过现有线程数时让 execute 先扩容。
        var queue = new ArrayBlockingQueue<Runnable>(settings.queueCapacity()) {
            @Override
            public boolean offer(Runnable task) {
                return senders.getPoolSize() >= inFlight() && super.offer(task);
            }
        };
        senders = new ThreadPoolExecutor(settings.corePoolSize(), settings.maximumPoolSize(), settings.keepAliveSeconds(),
                TimeUnit.SECONDS, queue, Thread.ofPlatform().name(settings.threadNamePrefix(), 1).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        meters.gauge(PREFIX + "pending", this, relay -> relay.backlog.pending());
        meters.gauge(PREFIX + "due", this, relay -> relay.backlog.due());
        meters.gauge(PREFIX + "sending", this, relay -> relay.backlog.sending());
        meters.gauge(PREFIX + "oldest.seconds", this, relay -> relay.backlog.oldestSeconds());
        meters.gauge(PREFIX + "pool.active", senders, ThreadPoolExecutor::getActiveCount);
        meters.gauge(PREFIX + "pool.queued", senders, pool -> pool.getQueue().size());
        meters.gauge(PREFIX + "pool.reserved", this, OutboxRelay::inFlight);
        meters.counter(PREFIX + "pool.rejected");
        for (String result : List.of("sent", "failed", "retry", "dead", "stale")) {
            meters.counter(PREFIX + "relay", "result", result);
        }
        meters.timer(PREFIX + "send");
    }

    private int inFlight() {
        return settings.maximumPoolSize() - slots.availablePermits();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        scanner.scheduleWithFixedDelay(this::sample, 0, settings.metricsIntervalMs(), TimeUnit.MILLISECONDS);
        schedule(0);
    }

    void sample() {
        try {
            backlog = mapper.backlog();
        } catch (RuntimeException error) {
            log.warn("Outbox 积压采样失败，保留上次快照", error);
        }
    }

    // 只允许一个扫描任务处于等待或执行状态。满载时最后由释放容量的线程唤醒。
    private synchronized void schedule(long delayMs) {
        if (scheduled || stopped || slots.availablePermits() == 0) return;
        scheduled = true;
        long delay = Math.max(TimeUnit.MILLISECONDS.toNanos(delayMs), resumeAt - System.nanoTime());
        scanner.schedule(this::scan, delay, TimeUnit.NANOSECONDS);
    }

    private synchronized void nextScan(long delayMs) {
        scheduled = false;
        schedule(delayMs);
    }

    private synchronized void backOff() {
        long now = System.nanoTime();
        if (resumeAt - now > 0) return; // 同一轮的多个发送错误只增加一次等待
        resumeAt = now + TimeUnit.MILLISECONDS.toNanos(500L << failures);
        failures = Math.min(4, failures + 1);
    }

    private synchronized void recovered() {
        failures = 0;
    }

    private void scan() {
        synchronized (this) {
            if (stopped || resumeAt - System.nanoTime() > 0) {
                nextScan(0);
                return;
            }
        }
        long delay = settings.outboxDelayMs();
        int reserved = Math.min(settings.batchSize(), slots.availablePermits());
        // 只有扫描线程能获取许可，工作线程只能归还。
        if (!slots.tryAcquire(reserved)) {
            nextScan(delay);
            return;
        }
        try {
            String token = UUID.randomUUID().toString();
            List<Job> jobs = claim(reserved, token);
            if (jobs.size() == reserved) delay = 0;
            slots.release(reserved - jobs.size());
            reserved = jobs.size();
            for (Job job : jobs) {
                var task = new Delivery(job, token);
                try {
                    senders.execute(task);
                    reserved--; // 许可随任务转交，直到写回结果才释放
                } catch (RejectedExecutionException rejected) {
                    meters.counter(PREFIX + "pool.rejected").increment();
                    task.releaseUnsent();
                    delay = settings.outboxDelayMs();
                }
            }
        } catch (RuntimeException error) {
            backOff();
            log.warn("Outbox 批量认领失败，稍后重试", error);
        } finally {
            slots.release(reserved);
            nextScan(delay);
        }
    }

    List<Job> claim(int limit, String token) {
        return tx.execute(status -> {
            List<Job> jobs = mapper.lockDue(limit);
            if (!jobs.isEmpty()) {
                var ids = jobs.stream().map(Job::id).toList();
                if (mapper.lease(ids, token, settings.leaseSeconds(), settings.maxAttempts()) != jobs.size()) {
                    throw new IllegalStateException("Outbox 批量认领行数不一致");
                }
            }
            return jobs;
        });
    }

    private final class Delivery implements Runnable {
        private final Job job;
        private final String token;

        Delivery(Job job, String token) {
            this.job = job;
            this.token = token;
        }

        @Override
        public void run() {
            try {
                deliver();
            } catch (RuntimeException error) {
                // 发送后落库结果未知，不能误判为网络失败。保留原租约，等待到期重领。
                backOff();
                log.warn("Outbox 状态写回失败 id={}", job.id(), error);
            } finally {
                slots.release();
                schedule(0);
            }
        }

        private void deliver() {
            if (job.attempts() >= settings.maxAttempts()) {
                failed(OutboxStatus.DEAD, 0, "租约恢复时已达到最大投递次数，最后一次结果未知");
                return;
            }
            Events event;
            try {
                event = json.readValue(job.payload(), Events.class);
            } catch (JsonProcessingException invalid) {
                failed(OutboxStatus.DEAD, 0, "本地消息格式无效");
                return;
            }
            Timer.Sample timer = Timer.start(meters);
            try {
                publisher.publish(job.id(), event, job.targetGroup());
            } catch (RuntimeException failure) {
                timer.stop(meters.timer(PREFIX + "send"));
                count("failed");
                backOff();
                int attempt = job.attempts() + 1;
                boolean exhausted = attempt >= settings.maxAttempts();
                long delay = exhausted ? 0 : 1L << Math.min(attempt, 8);
                String reason = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
                failed(exhausted ? OutboxStatus.DEAD : OutboxStatus.PENDING, delay,
                        reason.substring(0, Math.min(reason.length(), 390)));
                return;
            }
            timer.stop(meters.timer(PREFIX + "send"));
            recovered();
            count(mapper.sent(job.id(), token) == 1 ? "sent" : "stale");
        }

        private void failed(OutboxStatus status, long delay, String reason) {
            if (mapper.failed(job.id(), token, status, delay, reason) != 1) {
                count("stale");
                return;
            }
            count(status == OutboxStatus.DEAD ? "dead" : "retry");
            log.warn("消息投递未完成 id={}, status={}, error={}", job.id(), status, reason);
        }

        void releaseUnsent() {
            try {
                if (mapper.releaseUnsent(job.id(), token, job.attempts()) != 1) count("stale");
            } catch (RuntimeException error) {
                log.warn("未启动的发送任务释放失败，等待租约恢复 id={}", job.id(), error);
            }
        }
    }

    private void count(String result) {
        meters.counter(PREFIX + "relay", "result", result).increment();
    }

    @Override
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void close() {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            scanner.shutdown();
        }
        awaitStop(scanner, 6);
        senders.shutdown();
        awaitStop(senders, 10);
    }

    private void awaitStop(ExecutorService executor, int seconds) {
        try {
            if (executor.awaitTermination(seconds, TimeUnit.SECONDS)) return;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        for (Runnable pending : executor.shutdownNow()) {
            if (pending instanceof Delivery task) {
                task.releaseUnsent();
                slots.release();
            }
        }
    }
}

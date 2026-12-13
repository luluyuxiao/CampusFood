package com.campusfood.messaging.service;

import com.campusfood.messaging.mapper.OutboxMapper;
import com.campusfood.messaging.model.Events;
import com.campusfood.messaging.model.OutboxStatus;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

@Component
@ConditionalOnProperty(name = "campusfood.messaging.jobs-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 12;

    private final OutboxMapper mapper;
    private final TransactionTemplate tx;
    private final RocketPublisher publisher;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final int maxAttempts;

    public OutboxRelay(OutboxMapper mapper, TransactionTemplate tx, RocketPublisher publisher, ObjectMapper json,
                       MeterRegistry meters, @Value("${campusfood.messaging.max-attempts:8}") int maxAttempts) {
        this.mapper = mapper;
        this.tx = tx;
        this.publisher = publisher;
        this.json = json;
        this.meters = meters;
        this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${campusfood.messaging.outbox-delay-ms:700}")
    public void dispatch() {
        for (int index = 0; index < BATCH_SIZE; index++) {
            Lease lease = claim();
            if (lease == null) {
                return;
            }
            if (lease.job().attempts() >= maxAttempts) {
                failed(lease, OutboxStatus.DEAD, 0, "租约恢复时已达到最大投递次数，最后一次结果未知");
                continue;
            }
            try {
                publisher.publish(lease.job().id(), json.readValue(lease.job().payload(), Events.class),
                        lease.job().targetGroup());
            } catch (JsonProcessingException exception) {
                failed(lease, OutboxStatus.DEAD, 0, "本地消息格式无效");
                continue;
            } catch (RuntimeException exception) {
                int attempt = lease.job().attempts() + 1;
                boolean exhausted = attempt >= maxAttempts;
                long delay = exhausted ? 0 : Math.min(300, 1L << Math.min(attempt, 8));
                failed(lease, exhausted ? OutboxStatus.DEAD : OutboxStatus.PENDING, delay, summary(exception));
                return;
            }
            if (mapper.sent(lease.job().id(), lease.token()) == 1) {
                meters.counter("campusfood.outbox.relay", "result", "sent").increment();
            }
        }
    }

    private Lease claim() {
        return tx.execute(transaction -> {
            OutboxMapper.Job job = mapper.lockNextDue();
            if (job == null) {
                return null;
            }
            // SKIP LOCKED 只在认领事务里持锁。租约令牌防止已经过期的工作者覆盖新一轮的确认。
            String token = UUID.randomUUID().toString();
            mapper.leased(job.id(), token);
            return new Lease(job, token);
        });
    }

    private void failed(Lease lease, OutboxStatus status, long delay, String reason) {
        if (mapper.failed(lease.job().id(), lease.token(), status, delay, reason) == 1) {
            meters.counter("campusfood.outbox.relay", "result", status == OutboxStatus.DEAD ? "dead" : "retry").increment();
            log.warn("消息投递未完成 id={}, status={}, error={}", lease.job().id(), status, reason);
        }
    }

    private String summary(RuntimeException exception) {
        String message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        return message.substring(0, Math.min(390, message.length()));
    }

    private record Lease(OutboxMapper.Job job, String token) {}
}

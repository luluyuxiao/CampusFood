package com.campusfood.messaging;

import com.campusfood.common.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class OutboxService {
    private final OutboxMapper mapper;
    private final ObjectMapper json;
    private final Clock clock;

    public OutboxService(OutboxMapper mapper, ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void orderTimeout(long orderId, long merchantId, Instant expireAt) {
        insert(EventType.ORDER_TIMEOUT, orderId, merchantId, null, null, expireAt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void orderNotification(EventType type, long orderId, long merchantId, long userId, String status) {
        insert(type, orderId, merchantId, userId, status, clock.instant());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(EventType type, long businessId, long merchantId, Long userId, String status, Instant executeAt) {
        insert(type, businessId, merchantId, userId, status, executeAt);
    }

    private void insert(EventType type, long businessId, long merchantId, Long userId, String status, Instant executeAt) {
        // 这里只写本地表。发送放在独立线程和事务外，Broker 故障不会拉长业务持锁时间。
        Events event = new Events(UUID.randomUUID().toString(), type, businessId, merchantId, userId, status, executeAt);
        mapper.insert(event.id(), event, payload(event));
    }

    private String payload(Events event) {
        try {
            return json.writeValueAsString(event);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法序列化本地消息", exception);
        }
    }

    public List<EntryView> entries(long merchantId, OutboxStatus status, int limit) {
        int pageSize = Math.max(1, Math.min(100, limit));
        List<OutboxMapper.Entry> produced = mapper.list(merchantId, status, pageSize);
        if (status != null && status != OutboxStatus.DEAD) {
            return produced.stream().map(EntryView::from).toList();
        }
        return Stream.concat(produced.stream(), mapper.deadEntries(merchantId, pageSize).stream())
                .sorted(Comparator.comparing(OutboxMapper.Entry::createdAt).thenComparing(OutboxMapper.Entry::id).reversed())
                .limit(pageSize).map(EntryView::from).toList();
    }

    @Transactional
    public void retry(long merchantId, String id) {
        if (mapper.retry(id, merchantId) == 1) {
            return;
        }
        if (mapper.lockDead(id, merchantId) == null) {
            throw DomainException.notFound("OUTBOX_NOT_RETRYABLE", "没有可补偿的失败消息");
        }
        // 生成新的投递任务，消息体仍保留原事件 ID。补偿任务与已处理标记一同提交。
        String jobId = UUID.randomUUID().toString();
        mapper.replayDead(id, merchantId, jobId);
        mapper.markReplayed(id, merchantId, jobId);
    }

    @Transactional
    public void recordDead(String generation, Events event, int alreadyRetried) {
        mapper.recordDead(generation, event, payload(event), alreadyRetried + 1);
    }

    public record EntryView(String id, long businessId, EventType eventType, OutboxStatus status, int attempts,
                            Instant nextAttemptAt, Instant createdAt, String lastError) {
        static EntryView from(OutboxMapper.Entry entry) {
            return new EntryView(entry.id(), entry.businessId(), entry.eventType(), entry.status(), entry.attempts(),
                    entry.nextAttemptAt().toInstant(ZoneOffset.UTC), entry.createdAt().toInstant(ZoneOffset.UTC),
                    entry.lastError());
        }
    }
}

package com.campusfood.catalog.service;

import com.campusfood.catalog.mapper.InvalidationMapper;
import com.campusfood.catalog.mapper.InvalidationMapper.Change;
import com.campusfood.common.RedisKeys;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class CatalogInvalidator {
    private static final Logger log = LoggerFactory.getLogger(CatalogInvalidator.class);
    private final InvalidationMapper updates;
    private final ApplicationEventPublisher events;
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;

    public CatalogInvalidator(InvalidationMapper updates, ApplicationEventPublisher events,
                              StringRedisTemplate redis, MeterRegistry metrics) {
        this.updates = updates;
        this.events = events;
        this.redis = redis;
        this.metrics = metrics;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void mark(long merchantId) {
        var change = new Change(merchantId, UUID.randomUUID().toString(), 0);
        updates.mark(change.merchantId(), change.changeToken());
        events.publishEvent(change);
    }

    @Async("cacheMaintenanceExecutor")
    @TransactionalEventListener
    public void afterCommit(Change change) {
        invalidate(change);
    }

    @Scheduled(fixedDelayString = "${campusfood.cache.retry-ms:1500}")
    public void retry() {
        updates.pending().forEach(this::invalidate);
    }

    private void invalidate(Change change) {
        try {
            // 删除商家世代指针后旧键不可达。正在回源的旧查询仍只会写入旧世代，旧键自行过期。
            redis.delete(RedisKeys.catalogGeneration(change.merchantId()));
            updates.remove(change.merchantId(), change.changeToken());
            metrics.counter("campusfood.catalog.invalidation", "result", "success").increment();
        } catch (DataAccessException exception) {
            int delay = Math.min(60, 1 << Math.min(change.attempts(), 6));
            updates.postpone(change.merchantId(), change.changeToken(), change.attempts(), delay);
            metrics.counter("campusfood.catalog.invalidation", "result", "retry").increment();
            if (change.attempts() == 0 || change.attempts() % 10 == 0) {
                log.warn("Menu cache invalidation pending merchant={} attempts={}", change.merchantId(), change.attempts() + 1);
            }
        }
    }
}

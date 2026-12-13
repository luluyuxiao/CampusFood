package com.campusfood.coupon.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;

/** 标记只用于选择查询路径。Redis 读写故障不能改变 MySQL 的发券结果。 */
@Component
class CouponSoldOutMarker {
    private static final Logger LOG = LoggerFactory.getLogger(CouponSoldOutMarker.class);
    private static final String PREFIX = "cf:coupon:soldout:";
    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final Duration ttl;

    CouponSoldOutMarker(StringRedisTemplate redis,
                        @Value("${campusfood.coupon.sold-out-enabled:true}") boolean enabled,
                        @Value("${campusfood.coupon.sold-out-ttl-seconds:30}") long ttlSeconds) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("售罄标记有效期必须为正数");
        }
        this.redis = redis;
        this.enabled = enabled;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    boolean isMarked(long activityId) {
        if (!enabled) return false;
        try {
            return "1".equals(redis.opsForValue().get(PREFIX + activityId));
        } catch (RuntimeException ex) {
            LOG.warn("读取活动 {} 售罄标记失败，回源 MySQL", activityId, ex);
            return false;
        }
    }

    void mark(long activityId) {
        if (!enabled) return;
        afterCommit(() -> {
            try {
                // 并发确认售罄时不反复续期。
                redis.opsForValue().setIfAbsent(PREFIX + activityId, "1", ttl);
            } catch (RuntimeException ex) {
                LOG.warn("写入活动 {} 售罄标记失败", activityId, ex);
            }
        });
    }

    void clear(long activityId) {
        if (!enabled) return;
        afterCommit(() -> {
            try {
                redis.delete(PREFIX + activityId);
            } catch (RuntimeException ex) {
                LOG.warn("清理活动 {} 售罄标记失败，等待过期", activityId, ex);
            }
        });
    }

    private static void afterCommit(Runnable action) {
        // 发最后一张券及商家调库存都必须等最外层提交。无写入的回源确认可直接执行。
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}

package com.campusfood.coupon;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "campusfood.messaging.jobs-enabled", havingValue = "true", matchIfMissing = true)
class CouponRecovery {
    private static final Logger log = LoggerFactory.getLogger(CouponRecovery.class);
    private final CouponMapper mapper;
    private final CouponManagement management;
    private final CouponRedis redis;
    private final MeterRegistry metres;

    CouponRecovery(CouponMapper mapper, CouponManagement management, CouponRedis redis, MeterRegistry metres) {
        this.mapper = mapper;
        this.management = management;
        this.redis = redis;
        this.metres = metres;
    }

    @Scheduled(fixedDelayString = "${campusfood.coupon.recovery-delay-ms:1200}")
    public void warmDue() {
        for (CouponMapper.Activity activity : mapper.needsWarm()) {
            if (!management.tryWarm(activity)) {
                return;
            }
        }
    }

    @Scheduled(fixedDelayString = "${campusfood.coupon.recovery-delay-ms:1200}")
    public void settleDue() {
        for (CouponMapper.Receipt receipt : mapper.needsSettlementSync()) {
            try {
                redis.finish(receipt);
                mapper.receiptSynced(receipt.requestId());
                metres.counter("campusfood.coupon.settlement", "result", "succeeded").increment();
            } catch (DataAccessException exception) {
                mapper.deferSettlement(receipt.requestId());
                metres.counter("campusfood.coupon.settlement", "result", "retry").increment();
                log.warn("优惠券领取结果待同步 requestId={}, error={}", receipt.requestId(), exception.getMessage());
                return;
            }
        }
    }
}

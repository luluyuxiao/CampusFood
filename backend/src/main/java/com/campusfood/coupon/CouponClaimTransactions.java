package com.campusfood.coupon;

import com.campusfood.messaging.Events;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

@Service
public class CouponClaimTransactions {
    private final CouponMapper mapper;
    private final Clock clock;
    private final MeterRegistry meters;

    CouponClaimTransactions(CouponMapper mapper, Clock clock, MeterRegistry meters) {
        this.mapper = mapper;
        this.clock = clock;
        this.meters = meters;
    }

    @Transactional
    public ClaimStatus complete(Events event) {
        long activityId = event.businessId();
        long userId = event.userId();
        LocalDateTime acceptedAt = LocalDateTime.ofInstant(event.executeAt(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        mapper.reserveReceipt(event.id(), activityId, userId, acceptedAt);
        CouponMapper.Receipt saved = mapper.lockReceipt(event.id());
        if (saved.activityId() != activityId || saved.userId() != userId) {
            throw new IllegalStateException("优惠券领取请求身份不一致");
        }
        if (saved.status() != ClaimStatus.PENDING) {
            return saved.status();
        }
        if (!acceptedAt.equals(saved.acceptedAt())) {
            throw new IllegalStateException("优惠券领取受理时间不一致");
        }
        // 锁定活动后再读领取记录，串行化同活动的最终库存更新，允许不同活动并发。
        CouponMapper.Activity activity = mapper.lockActivity(activityId);
        if (activity == null || activity.merchantId() != event.merchantId() || !mapper.merchantEnabled(event.merchantId())) {
            return fail(event, "优惠券活动已不可用");
        }
        if (acceptedAt.isBefore(activity.startAt()) || !acceptedAt.isBefore(activity.endAt())
                || !activity.validUntil().isAfter(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))) {
            return fail(event, "优惠券已超出可用时间");
        }
        if (!mapper.userEnabled(userId)) {
            return fail(event, "账号已不可用");
        }
        if (mapper.existingCoupon(activityId, userId) != null) {
            return fail(event, "同一活动只能领取一次");
        }
        if (mapper.takeStock(activityId) != 1) {
            return fail(event, "优惠券已领完");
        }
        mapper.issue(activityId, userId, activity.validUntil());
        mapper.finishReceipt(event.id(), ClaimStatus.SUCCEEDED, "领取成功");
        return ClaimStatus.SUCCEEDED;
    }

    public void recordOutcome(ClaimStatus status) {
        // 调用方在事务成功返回后记录交付结果。重复投递会重复计数，发行量应看 MySQL。
        meters.counter("campusfood.coupon.delivery", "outcome", status.name()).increment();
    }

    private ClaimStatus fail(Events event, String reason) {
        // 确定失败与未知提交结果必须分开。异常会回滚并交给 Broker 重试，由终态记录触发 Redis 补偿。
        mapper.finishReceipt(event.id(), ClaimStatus.FAILED, reason);
        return ClaimStatus.FAILED;
    }
}

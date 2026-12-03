package com.campusfood.coupon;

import com.campusfood.common.DomainException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class CouponManagement {
    private static final Logger log = LoggerFactory.getLogger(CouponManagement.class);
    private final CouponMapper mapper;
    private final CouponRedis redis;
    private final Clock clock;
    private final MeterRegistry meters;

    CouponManagement(CouponMapper mapper, CouponRedis redis, Clock clock, MeterRegistry meters) {
        this.mapper = mapper;
        this.redis = redis;
        this.clock = clock;
        this.meters = meters;
    }

    public List<CouponViews.Activity> activities(long merchantId) {
        return mapper.merchantActivities(merchantId).stream().map(CouponViews.Activity::from).toList();
    }

    public CouponViews.Activity publish(long merchantId, CouponViews.ActivityInput input) {
        Instant start = millis(input.startAt());
        Instant end = millis(input.endAt());
        Instant validity = millis(input.validUntil());
        if (!start.isBefore(end) || !end.isBefore(validity) || !end.isAfter(clock.instant())
                || utc(start).getYear() < 1000 || utc(validity).getYear() > 9999) {
            throw DomainException.badRequest("INVALID_COUPON_TIME", "结束时间须晚于当前时间及开始时间，有效期须晚于结束时间");
        }
        var draft = new CouponMapper.NewActivity(merchantId, input.title().strip(), input.totalStock(),
                input.amount(), input.threshold(), utc(start), utc(end), utc(validity));
        mapper.insert(draft);
        CouponMapper.Activity activity = owned(merchantId, draft.getId());
        tryWarm(activity);
        return CouponViews.Activity.from(activity);
    }

    public CouponViews.Activity adjust(long merchantId, long id, int delta) {
        CouponMapper.Activity before = owned(merchantId, id);
        if (delta == 0) {
            return CouponViews.Activity.from(before);
        }
        if (mapper.adjustBeforeStart(id, delta) == 0) {
            throw DomainException.conflict("COUPON_STOCK_NOT_ADJUSTABLE", "仅可在活动开始前调整库存，且总库存须在 1 至 100 万之间");
        }
        CouponMapper.Activity activity = owned(merchantId, id);
        tryWarm(activity);
        return CouponViews.Activity.from(activity);
    }

    public CouponViews.Activity warm(long merchantId, long id) {
        CouponMapper.Activity activity = owned(merchantId, id);
        try {
            synchronize(activity);
        } catch (DataAccessException exception) {
            throw DomainException.unavailable("COUPON_WARM_UNAVAILABLE", "活动预热暂不可用，请稍后再试");
        }
        return CouponViews.Activity.from(activity);
    }

    boolean tryWarm(CouponMapper.Activity activity) {
        try {
            synchronize(activity);
            return true;
        } catch (DataAccessException | DomainException exception) {
            // 发布和改库存已在 MySQL 提交，回填失败由活动版本与下次预热时间驱动重试。
            mapper.deferWarm(activity.id(), activity.revision());
            meters.counter("campusfood.coupon.warm", "result", "failed").increment();
            log.warn("优惠券活动预热待重试 activityId={}, error={}", activity.id(), exception.getMessage());
            return false;
        }
    }

    private void synchronize(CouponMapper.Activity activity) {
        long preparation = redis.prepare(activity);
        if (preparation == 0) {
            return;
        }
        if (preparation < 0) {
            throw DomainException.unavailable("COUPON_WARM_RECONCILE_REQUIRED", "活动状态缺失，请先核对持久化数据及在途领取");
        }
        if (!activity.initialized()) {
            mapper.markInitialized(activity.id());
        }
        if (!redis.open(activity)) {
            throw DomainException.unavailable("COUPON_WARM_INCOMPLETE", "活动未完成预热，请稍后再试");
        }
        mapper.markWarmed(activity.id(), activity.revision());
        meters.counter("campusfood.coupon.warm", "result", "succeeded").increment();
    }

    private CouponMapper.Activity owned(long merchantId, long id) {
        CouponMapper.Activity activity = mapper.activity(id);
        if (activity == null || activity.merchantId() != merchantId) {
            throw DomainException.notFound("COUPON_ACTIVITY_NOT_FOUND", "优惠券活动不存在");
        }
        return activity;
    }

    private static Instant millis(Instant value) {
        return value.truncatedTo(ChronoUnit.MILLIS);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

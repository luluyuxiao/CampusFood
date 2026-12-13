package com.campusfood.coupon.service;

import com.campusfood.common.DomainException;
import com.campusfood.coupon.mapper.CouponMapper;
import com.campusfood.coupon.model.CouponModels;
import com.campusfood.coupon.model.CouponViews;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Service
@Transactional
public class CouponManagement {
    private final CouponMapper mapper;
    private final Clock clock;
    private final CouponSoldOutMarker soldOut;

    CouponManagement(CouponMapper mapper, Clock clock, CouponSoldOutMarker soldOut) {
        this.mapper = mapper;
        this.clock = clock;
        this.soldOut = soldOut;
    }

    @Transactional(readOnly = true)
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
        var draft = new CouponModels.NewActivity(merchantId, input.title().strip(), input.totalStock(),
                input.amount(), input.threshold(), utc(start), utc(end), utc(validity));
        mapper.insert(draft);
        CouponModels.Activity activity = owned(merchantId, draft.getId());
        return CouponViews.Activity.from(activity);
    }

    public CouponViews.Activity adjust(long merchantId, long id, int delta) {
        CouponModels.Activity before = owned(merchantId, id);
        if (delta == 0) {
            return CouponViews.Activity.from(before);
        }
        if (mapper.adjustBeforeStart(id, delta) == 0) {
            throw DomainException.conflict("COUPON_STOCK_NOT_ADJUSTABLE", "仅可在活动开始前调整库存，且总库存须在 1 至 100 万之间");
        }
        soldOut.clear(id);
        CouponModels.Activity activity = owned(merchantId, id);
        return CouponViews.Activity.from(activity);
    }

    private CouponModels.Activity owned(long merchantId, long id) {
        CouponModels.Activity activity = mapper.activity(id);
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

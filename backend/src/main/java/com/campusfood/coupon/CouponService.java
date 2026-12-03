package com.campusfood.coupon;

import com.campusfood.common.DomainException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
public class CouponService {
    private final CouponMapper mapper;
    private final CouponRedis redis;
    private final MeterRegistry metrics;

    CouponService(CouponMapper mapper, CouponRedis redis, MeterRegistry metrics) {
        this.mapper = mapper;
        this.redis = redis;
        this.metrics = metrics;
    }

    public List<CouponViews.Activity> activities(Long merchantId) {
        return mapper.publicActivities(merchantId).stream().map(CouponViews.Activity::from).toList();
    }

    public List<CouponViews.Mine> myCoupons(long userId, Long merchantId) {
        return mapper.myCoupons(userId, merchantId).stream().map(CouponViews.Mine::from).toList();
    }

    public CouponViews.Claim claim(long activityId, long userId) {
        if (activityId <= 0) {
            throw DomainException.notFound("COUPON_ACTIVITY_NOT_FOUND", "优惠券活动不存在");
        }
        String requestId = UUID.randomUUID().toString();
        String response;
        try {
            response = redis.claim(activityId, userId, requestId);
        } catch (DataAccessException exception) {
            throw busy();
        }
        if (response == null) {
            throw busy();
        }
        String[] result = response.split("[|]", 2);
        metrics.counter("campusfood.coupon.admission", "result", result[0]).increment();
        return switch (result[0]) {
            case "PENDING" -> CouponViews.Claim.pending(result[1], activityId);
            case "KNOWN" -> result(result[1], userId);
            case "NOT_READY" -> throw busy();
            case "NOT_STARTED" -> throw DomainException.conflict("COUPON_NOT_STARTED", "活动尚未开始");
            case "ENDED" -> throw DomainException.conflict("COUPON_ENDED", "活动已经结束");
            case "SOLD_OUT" -> throw DomainException.conflict("COUPON_SOLD_OUT", "优惠券已领完");
            default -> throw new IllegalStateException("未知的优惠券准入结果");
        };
    }

    public CouponViews.Claim result(String requestId, long userId) {
        CouponMapper.Receipt receipt = mapper.ownedReceipt(requestId, userId);
        if (receipt != null) {
            return CouponViews.Claim.from(receipt);
        }
        Long activityId;
        try {
            activityId = redis.pendingActivity(requestId, userId);
        } catch (DataAccessException exception) {
            throw busy();
        }
        if (activityId != null) {
            return CouponViews.Claim.pending(requestId, activityId);
        }
        // 首次 SQL 读取之后可能刚提交结果并删除 Redis 暂占索引，重新查一次避免将成功错误报告为 404。
        receipt = mapper.ownedReceipt(requestId, userId);
        if (receipt != null) {
            return CouponViews.Claim.from(receipt);
        }
        throw DomainException.notFound("COUPON_REQUEST_NOT_FOUND", "领取请求不存在");
    }

    private DomainException busy() {
        return DomainException.unavailable("COUPON_TEMPORARILY_UNAVAILABLE", "领取服务暂不可用，请稍后重试");
    }
}

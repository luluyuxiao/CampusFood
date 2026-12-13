package com.campusfood.coupon.service;

import com.campusfood.common.DomainException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
class CouponRateLimiter {
    private static final DefaultRedisScript<Long> WINDOW = new DefaultRedisScript<>();
    static {
        WINDOW.setLocation(new ClassPathResource("lua/coupon_rate_limit.lua"));
        WINDOW.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final long userWindowMs;
    private final int userMaxRequests;
    private final boolean activityRateEnabled;
    private final long activityWindowMs;
    private final int activityMaxRequests;

    CouponRateLimiter(StringRedisTemplate redis,
                      @Value("${campusfood.coupon.rate-window-ms:10000}") long userWindowMs,
                      @Value("${campusfood.coupon.rate-max-requests:5}") int userMaxRequests,
                      @Value("${campusfood.coupon.activity-rate-enabled:true}") boolean activityRateEnabled,
                      @Value("${campusfood.coupon.activity-rate-window-ms:1000}") long activityWindowMs,
                      @Value("${campusfood.coupon.activity-rate-max-requests:200}") int activityMaxRequests) {
        if (userWindowMs < 1 || userMaxRequests < 1 || activityWindowMs < 1 || activityMaxRequests < 1) {
            throw new IllegalArgumentException("领券窗口和请求上限必须为正数");
        }
        this.redis = redis;
        this.userWindowMs = userWindowMs;
        this.userMaxRequests = userMaxRequests;
        this.activityRateEnabled = activityRateEnabled;
        this.activityWindowMs = activityWindowMs;
        this.activityMaxRequests = activityMaxRequests;
    }

    void check(long activityId, long userId) {
        // 每次 Lua 只访问一个键，两级窗口可分布在不同的 Redis Cluster 槽。
        String requestId = UUID.randomUUID().toString();
        String userKey = "cf:coupon:rate:" + activityId + ":" + userId;
        if (!allow(userKey, userWindowMs, userMaxRequests, requestId)) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "COUPON_RATE_LIMITED", "领取过于频繁，请稍后重试。");
        }
        // 用户级拒绝不消耗活动额度。活动级拒绝时保留用户计数，约束同一用户的连续重试。
        if (activityRateEnabled && !allow("cf:coupon:activity:rate:" + activityId,
                activityWindowMs, activityMaxRequests, requestId)) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "COUPON_ACTIVITY_RATE_LIMITED",
                    "当前活动参与人数较多，请稍后重试。");
        }
    }

    private boolean allow(String key, long windowMs, int maxRequests, String requestId) {
        Long accepted;
        try {
            accepted = redis.execute(WINDOW, List.of(key), Long.toString(windowMs),
                    Integer.toString(maxRequests), requestId);
        } catch (DataAccessException exception) {
            accepted = null;
        }
        if (accepted == null) {
            throw DomainException.unavailable("COUPON_TEMPORARILY_UNAVAILABLE", "领券服务暂不可用，请稍后重试");
        }
        return accepted == 1;
    }
}

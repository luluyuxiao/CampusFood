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
    private final long windowMs;
    private final int maxRequests;

    CouponRateLimiter(StringRedisTemplate redis,
                      @Value("${campusfood.coupon.rate-window-ms:10000}") long windowMs,
                      @Value("${campusfood.coupon.rate-max-requests:5}") int maxRequests) {
        if (windowMs < 1 || maxRequests < 1) {
            throw new IllegalArgumentException("领券窗口和请求上限必须为正数");
        }
        this.redis = redis;
        this.windowMs = windowMs;
        this.maxRequests = maxRequests;
    }

    void check(long activityId, long userId) {
        String key = "cf:coupon:rate:" + activityId + ":" + userId;
        Long accepted;
        try {
            accepted = redis.execute(WINDOW, List.of(key), Long.toString(windowMs),
                    Integer.toString(maxRequests), UUID.randomUUID().toString());
        } catch (DataAccessException exception) {
            accepted = null;
        }
        if (accepted == null) {
            throw DomainException.unavailable("COUPON_TEMPORARILY_UNAVAILABLE", "领券服务暂不可用，请稍后重试");
        }
        if (accepted == 0) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "COUPON_RATE_LIMITED", "领取过于频繁，请稍后重试");
        }
    }
}

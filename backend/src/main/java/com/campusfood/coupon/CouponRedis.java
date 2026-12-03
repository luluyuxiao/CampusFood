package com.campusfood.coupon;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.ZoneOffset;
import java.util.List;

@Component
class CouponRedis {
    private static final DefaultRedisScript<Long> WARM = script("coupon_warm", Long.class);
    private static final DefaultRedisScript<Long> OPEN = script("coupon_open", Long.class);
    private static final DefaultRedisScript<String> CLAIM = script("coupon_claim", String.class);
    private static final DefaultRedisScript<Long> FINISH = script("coupon_finish", Long.class);
    private final StringRedisTemplate redis;

    CouponRedis(StringRedisTemplate redis) {
        this.redis = redis;
    }

    long prepare(CouponMapper.Activity activity) {
        return redis.execute(WARM, List.of(CouponKeys.activity(activity.id()), CouponKeys.users(activity.id())),
                Long.toString(activity.startAt().toInstant(ZoneOffset.UTC).toEpochMilli()),
                Long.toString(activity.endAt().toInstant(ZoneOffset.UTC).toEpochMilli()),
                Long.toString(activity.endAt().plusDays(7).toInstant(ZoneOffset.UTC).toEpochMilli()),
                Integer.toString(activity.totalStock()), Integer.toString(activity.stock()),
                Long.toString(activity.revision()), activity.initialized() ? "0" : "1",
                Long.toString(activity.merchantId()));
    }

    boolean open(CouponMapper.Activity activity) {
        return Long.valueOf(1).equals(redis.execute(OPEN,
                List.of(CouponKeys.activity(activity.id()), CouponKeys.users(activity.id())),
                Long.toString(activity.revision())));
    }

    String claim(long activityId, long userId, String requestId) {
        return redis.execute(CLAIM, List.of(CouponKeys.activity(activityId), CouponKeys.users(activityId),
                CouponKeys.STREAM, CouponKeys.request(requestId)), Long.toString(userId), Long.toString(activityId),
                requestId);
    }

    Long pendingActivity(String requestId, long userId) {
        String pending = redis.opsForValue().get(CouponKeys.request(requestId));
        String owner = userId + "|";
        return pending != null && pending.startsWith(owner) ? Long.parseLong(pending.substring(owner.length())) : null;
    }

    void finish(CouponMapper.Receipt receipt) {
        redis.execute(FINISH, List.of(CouponKeys.activity(receipt.activityId()), CouponKeys.users(receipt.activityId()),
                        CouponKeys.request(receipt.requestId())), Long.toString(receipt.userId()), receipt.requestId(),
                receipt.status().name());
    }

    static <T> DefaultRedisScript<T> script(String name, Class<T> type) {
        var definition = new DefaultRedisScript<T>();
        definition.setLocation(new ClassPathResource("lua/" + name + ".lua"));
        definition.setResultType(type);
        return definition;
    }
}

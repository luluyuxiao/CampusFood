package com.campusfood.coupon;

final class CouponKeys {
    // Stream 与 Lua 中的活动、用户及请求键使用同一个槽位，保持脚本的原子操作范围。
    private static final String PREFIX = "cf:{coupon}:";
    static final String STREAM = PREFIX + "events";
    static final String GROUP = "rabbit-relay";

    private CouponKeys() {
    }

    static String activity(long id) {
        return PREFIX + "activity:" + id;
    }

    static String users(long id) {
        return PREFIX + "users:" + id;
    }

    static String request(String requestId) {
        return PREFIX + "request:" + requestId;
    }
}

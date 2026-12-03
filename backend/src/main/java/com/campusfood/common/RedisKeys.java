package com.campusfood.common;

public final class RedisKeys {
    public static final String ORDER_EVENTS = "cf:orders:notifications:v1";
    private static final String CATALOG = "cf:catalog:v1:";

    private RedisKeys() {
    }

    public static String session(String id) {
        return "cf:auth:session:" + id;
    }

    public static String webSocketTicket(String id) {
        return "cf:auth:ticket:" + id;
    }

    public static String catalogGeneration(long merchantId) {
        return CATALOG + merchantId + ":generation";
    }

    public static String catalogEntry(long merchantId, String generation, String key) {
        return CATALOG + merchantId + ":" + generation + ":" + key;
    }

    public static String cacheLock(String cacheKey) {
        return cacheKey + ":lock";
    }
}

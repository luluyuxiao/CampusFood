package com.campusfood.messaging;

public final class RabbitRoutes {
    public static final String EVENTS = "campusfood.events";
    public static final String DELAY = "campusfood.delay";
    public static final String RETRIES = "campusfood.retries";
    public static final String DEAD = "campusfood.dead";

    public static final String TIMEOUT_QUEUE = "campusfood.order.timeout";
    public static final String NOTIFY_QUEUE = "campusfood.order.notify";
    public static final String CLAIM_QUEUE = "campusfood.coupon.claim";
    public static final String DELAY_QUEUE = "campusfood.order.delay";
    public static final String DEAD_QUEUE = "campusfood.failed";
    public static final String INVALID_QUEUE = "campusfood.failed.invalid";

    public static final String TIMEOUT = "order.timeout";
    public static final String NOTIFY = "order.notify";
    public static final String CLAIM = "coupon.claim";
    public static final String DELAY_ORDER = "order.delay";
    public static final String FAILED = "failed";
    public static final String INVALID = "invalid";

    private RabbitRoutes() {
    }

    static String event(EventType type) {
        return switch (type) {
            case ORDER_TIMEOUT -> TIMEOUT;
            case COUPON_CLAIM -> CLAIM;
            case NEW_ORDER, ORDER_UPDATED, ORDER_URGED -> NOTIFY;
        };
    }
}

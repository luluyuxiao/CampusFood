package com.campusfood.messaging.model;

import java.time.Instant;

/** 重投与人工重放沿用业务事件 ID 和原始截止时间。 */
public record Events(String id, EventType type, long businessId, long merchantId,
                     Long userId, String status, Instant executeAt) {
    /** 取消可能是未支付关单，也可能是退款，业务消费者还要核实订单和支付流水。 */
    public boolean affectsSettlement() {
        return (type == EventType.NEW_ORDER && "PAID".equals(status))
                || (type == EventType.ORDER_UPDATED && "CANCELLED".equals(status));
    }
}

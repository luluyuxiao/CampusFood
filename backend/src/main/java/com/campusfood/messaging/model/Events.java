package com.campusfood.messaging.model;

import java.time.Instant;

/** 重投与人工重放沿用业务事件 ID 和原始截止时间。 */
public record Events(String id, EventType type, long businessId, long merchantId,
                     Long userId, String status, Instant executeAt) {
}

package com.campusfood.messaging;

import java.time.Instant;

/** RabbitMQ 中稳定的事件信封。业务重试和消息重投沿用 id，只有投递确认关联号改变。 */
public record Events(String id, EventType type, long businessId, long merchantId,
                     Long userId, String status, Instant executeAt) {
}

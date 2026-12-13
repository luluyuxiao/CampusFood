package com.campusfood.order.model;

import com.campusfood.order.model.OrderModels.ItemType;
import java.time.Instant;

public record StockMovement(long id, long merchantId, ItemType type, long productId, int delta, int stockAfter,
                            Reason reason, Long orderId, ActorType actorType, Long actorId, String actorName,
                            Instant createdAt) {
    public enum Reason {
        OPENING_BALANCE, PRODUCT_CREATED, MANUAL_ADJUSTMENT, ORDER_RESERVED,
        USER_CANCELLED, ORDER_EXPIRED, MERCHANT_REJECTED
    }

    public enum ActorType { USER, EMPLOYEE, SYSTEM }
}

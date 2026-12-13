package com.campusfood.points.model;

import java.time.Instant;
import java.util.List;

public record Points(long balance, List<Entry> entries) {
    public enum Reason { PAYMENT, REFUND }

    public record Entry(long id, long orderId, long delta, Reason reason, Instant createdAt) {}
}

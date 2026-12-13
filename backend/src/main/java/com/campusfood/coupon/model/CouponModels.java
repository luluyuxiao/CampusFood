package com.campusfood.coupon.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public final class CouponModels {
    private CouponModels() {
    }

    public record Activity(long id, long merchantId, String title, int totalStock, int stock, BigDecimal amount,
                    BigDecimal threshold, LocalDateTime startAt, LocalDateTime endAt, LocalDateTime validUntil) {}

    public record Receipt(String requestId, long activityId, long userId, ClaimStatus status, String message,
                   LocalDateTime acceptedAt) {}

    public record OwnedCoupon(long id, long activityId, String title, BigDecimal amount, BigDecimal threshold,
                              UserCouponStatus status, LocalDateTime validUntil, int remainingStock) {}

    public static final class NewActivity {
        private Long id;
        private final long merchantId;
        private final String title;
        private final int totalStock;
        private final BigDecimal amount;
        private final BigDecimal threshold;
        private final LocalDateTime startAt;
        private final LocalDateTime endAt;
        private final LocalDateTime validUntil;

        public NewActivity(long merchantId, String title, int totalStock, BigDecimal amount, BigDecimal threshold,
                    LocalDateTime startAt, LocalDateTime endAt, LocalDateTime validUntil) {
            this.merchantId = merchantId;
            this.title = title;
            this.totalStock = totalStock;
            this.amount = amount;
            this.threshold = threshold;
            this.startAt = startAt;
            this.endAt = endAt;
            this.validUntil = validUntil;
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }
    }
}

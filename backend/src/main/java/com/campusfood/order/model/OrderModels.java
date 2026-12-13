package com.campusfood.order.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

public final class OrderModels {
    private OrderModels() {}

    public enum ItemType { DISH, SETMEAL }

    public enum Status { PENDING_PAYMENT, PAID, PREPARING, READY, COMPLETED, CANCELLED }

    public enum Action {
        ACCEPT(Status.PAID, Status.PREPARING),
        REJECT(Status.PAID, Status.CANCELLED),
        READY(Status.PREPARING, Status.READY),
        COMPLETE(Status.READY, Status.COMPLETED);

        private final Status from;
        private final Status to;

        Action(Status from, Status to) {
            this.from = from;
            this.to = to;
        }

        public Status from() {
            return from;
        }

        public Status to() {
            return to;
        }
    }

    public record CartInput(@Positive long merchantId, @NotNull ItemType type, @Positive long productId,
                            @NotNull @Min(0) @Max(99) Integer quantity) {}

    public record Checkout(@Positive long merchantId, @Positive Long couponId, @Size(max = 250) String remark) {
        public Checkout {
            remark = remark == null ? "" : remark.strip();
        }
    }

    public record Transition(@NotNull Action action, @Size(max = 250) String reason, @Size(max = 128) String pickupCode) {}

    public record PickupInput(@NotBlank @Size(max = 128) String code) {}

    public record PickupCode(long orderId, String code, Instant expiresAt) {}

    public record PickupReceipt(long orderId, boolean alreadyPickedUp, Instant redeemedAt) {}

    public record PickupRow(long id, long userId, Status status, LocalDateTime pickupRedeemedAt) {}

    public record ReviewInput(@Positive long orderDetailId, @NotNull @Min(1) @Max(5) Integer rating,
                              @NotBlank @Size(max = 500) String comment) {}

    public record ReviewVisibility(@NotNull Boolean visible) {}

    public record CartItem(ItemType type, long productId, String name, String imageUrl, BigDecimal price,
                           int quantity, int stock, boolean available, BigDecimal lineTotal) {}

    public record Cart(long merchantId, List<CartItem> items, BigDecimal total) {}

    public record Detail(long id, ItemType type, long productId, String name, BigDecimal unitPrice, int quantity,
                         BigDecimal lineTotal, boolean reviewed) {}

    public record Order(long id, long merchantId, String merchantName, Status status, BigDecimal subtotal,
                        BigDecimal discount, BigDecimal total, Instant expireAt, Instant createdAt, Instant paidAt,
                        String remark, String cancelReason, Instant lastUrgedAt, List<Detail> details, Long couponId) {}

    public record Review(long id, long orderId, long orderDetailId, String productName, int rating, String comment,
                         String displayName, boolean visible, Instant createdAt) {}

    public record ReviewSummary(int rating, String comment, String displayName, Instant createdAt) {}

    public record Daily(LocalDate date, BigDecimal revenue, long orderCount) {}

    public record Popular(String name, long quantity) {}

    public record Stats(BigDecimal revenue, long orderCount, long completedCount, List<Daily> daily,
                        List<Popular> popular) {}

    public record CartLine(ItemType type, long productId, int quantity) {}

    public record Product(long id, String name, BigDecimal price, int stock, boolean available) {}

    public record PricedLine(ItemType type, long productId, String name, BigDecimal price, int quantity) {}

    public record CouponTerms(BigDecimal amount, BigDecimal minimum) {}

    public record OrderRow(long id, long userId, long merchantId, String merchantName, Status status, BigDecimal subtotal,
                    BigDecimal discount, BigDecimal total, LocalDateTime expireAt, LocalDateTime createdAt,
                    LocalDateTime paidAt, String remark, String cancelReason, LocalDateTime lastUrgedAt,
                    Long couponId) {
        public Order view(List<Detail> details) {
            return new Order(id, merchantId, merchantName, status, subtotal, discount, total,
                    utc(expireAt), utc(createdAt), utc(paidAt), remark, cancelReason, utc(lastUrgedAt), details, couponId);
        }
    }

    public record OrderDetailRow(long orderId, long id, ItemType type, long productId, String name, BigDecimal unitPrice,
                          int quantity, BigDecimal lineTotal, boolean reviewed) {
        public Detail view() {
            return new Detail(id, type, productId, name, unitPrice, quantity, lineTotal, reviewed);
        }
    }

    public record OrderDraft(long userId, long merchantId, String requestKey, Long couponId, BigDecimal subtotal,
                      BigDecimal discount, BigDecimal total, String remark, LocalDateTime createdAt,
                      LocalDateTime expireAt) {}

    public record DueOrder(long id, LocalDateTime expireAt) {}

    public record PendingSummaryRow(long pendingCount, long overdueCount, long oldestWaitingSeconds,
                                    Long overdueOrderId) {}

    public record PendingSummary(long pendingCount, long overdueCount, long oldestWaitingSeconds,
                                 List<Long> overdueOrderIds, int overdueAfterSeconds,
                                 int reminderIntervalSeconds, int pollIntervalSeconds) {}

    public record Payment(BigDecimal amount, String status, LocalDateTime paidAt, LocalDateTime refundedAt) {
        public boolean refunded() {
            return "REFUNDED".equals(status);
        }

        public LocalDate salesDate() {
            return utc(paidAt).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
        }
    }

    public record DailyOrders(LocalDate date, long orderCount, long completedCount) {}

    public record DailyRevenue(LocalDate date, BigDecimal revenue) {}

    public record ReviewRow(long id, long orderId, long orderDetailId, String productName, int rating, String comment,
                     String displayName, boolean visible, LocalDateTime createdAt) {
        public Review view() {
            return new Review(id, orderId, orderDetailId, productName, rating, comment, displayName, visible, utc(createdAt));
        }
    }

    public record ReviewSummaryRow(int rating, String comment, String displayName, LocalDateTime createdAt) {
        public ReviewSummary view() {
            return new ReviewSummary(rating, comment, displayName, utc(createdAt));
        }
    }

    public static Instant utc(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}

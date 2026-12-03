package com.campusfood.order;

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

        final Status from;
        final Status to;

        Action(Status from, Status to) {
            this.from = from;
            this.to = to;
        }
    }

    public record CartInput(@Positive long merchantId, @NotNull ItemType type, @Positive long productId,
                            @NotNull @Min(0) @Max(99) Integer quantity) {}

    public record Checkout(@Positive long merchantId, @Positive Long couponId, @Size(max = 250) String remark) {
        public Checkout {
            remark = remark == null ? "" : remark.strip();
        }
    }

    public record Transition(@NotNull Action action, @Size(max = 250) String reason) {}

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

    record CartLine(ItemType type, long productId, int quantity) {}

    record Product(long id, String name, BigDecimal price, int stock, boolean available) {}

    record PricedLine(ItemType type, long productId, String name, BigDecimal price, int quantity) {}

    record CouponTerms(BigDecimal amount, BigDecimal minimum) {}

    record OrderRow(long id, long userId, long merchantId, String merchantName, Status status, BigDecimal subtotal,
                    BigDecimal discount, BigDecimal total, LocalDateTime expireAt, LocalDateTime createdAt,
                    LocalDateTime paidAt, String remark, String cancelReason, LocalDateTime lastUrgedAt,
                    Long couponId) {
        Order view(List<Detail> details) {
            return new Order(id, merchantId, merchantName, status, subtotal, discount, total,
                    utc(expireAt), utc(createdAt), utc(paidAt), remark, cancelReason, utc(lastUrgedAt), details, couponId);
        }
    }

    record OrderDetailRow(long orderId, long id, ItemType type, long productId, String name, BigDecimal unitPrice,
                          int quantity, BigDecimal lineTotal, boolean reviewed) {
        Detail view() {
            return new Detail(id, type, productId, name, unitPrice, quantity, lineTotal, reviewed);
        }
    }

    record OrderDraft(long userId, long merchantId, String requestKey, Long couponId, BigDecimal subtotal,
                      BigDecimal discount, BigDecimal total, String remark, LocalDateTime createdAt,
                      LocalDateTime expireAt) {}

    record DueOrder(long id, LocalDateTime expireAt) {}

    record DailyOrders(LocalDate date, long orderCount, long completedCount) {}

    record DailyRevenue(LocalDate date, BigDecimal revenue) {}

    record ReviewRow(long id, long orderId, long orderDetailId, String productName, int rating, String comment,
                     String displayName, boolean visible, LocalDateTime createdAt) {
        Review view() {
            return new Review(id, orderId, orderDetailId, productName, rating, comment, displayName, visible, utc(createdAt));
        }
    }

    record ReviewSummaryRow(int rating, String comment, String displayName, LocalDateTime createdAt) {
        ReviewSummary view() {
            return new ReviewSummary(rating, comment, displayName, utc(createdAt));
        }
    }

    static Instant utc(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}

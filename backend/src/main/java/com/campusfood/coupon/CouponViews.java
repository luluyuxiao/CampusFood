package com.campusfood.coupon;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;

public final class CouponViews {
    private CouponViews() {
    }

    public record ActivityInput(@NotBlank @Size(max = 100) String title,
                                @Min(1) @Max(1_000_000) int totalStock,
                                @NotNull @DecimalMin("0.01") @Digits(integer = 8, fraction = 2) BigDecimal amount,
                                @NotNull @DecimalMin("0.00") @Digits(integer = 8, fraction = 2) BigDecimal threshold,
                                @NotNull Instant startAt, @NotNull Instant endAt, @NotNull Instant validUntil) {}

    public record StockInput(@Min(-1_000_000) @Max(1_000_000) int delta) {}

    public record Activity(long id, long merchantId, String title, int totalStock, int stock,
                           BigDecimal amount, BigDecimal threshold, Instant startAt, Instant endAt, Instant validUntil) {
        static Activity from(CouponMapper.Activity row) {
            return new Activity(row.id(), row.merchantId(), row.title(), row.totalStock(), row.stock(),
                    row.amount(), row.threshold(), row.startAt().toInstant(ZoneOffset.UTC),
                    row.endAt().toInstant(ZoneOffset.UTC), row.validUntil().toInstant(ZoneOffset.UTC));
        }
    }

    public record Claim(String requestId, long activityId, ClaimStatus status, String message) {
        static Claim from(CouponMapper.Receipt receipt) {
            return new Claim(receipt.requestId(), receipt.activityId(), receipt.status(), receipt.message());
        }

        static Claim pending(String requestId, long activityId) {
            return new Claim(requestId, activityId, ClaimStatus.PENDING, "领取申请处理中");
        }
    }

    public record Mine(long id, long activityId, String title, BigDecimal amount, BigDecimal threshold,
                       UserCouponStatus status, Instant validUntil) {
        static Mine from(CouponMapper.OwnedCoupon row) {
            return new Mine(row.id(), row.activityId(), row.title(), row.amount(), row.threshold(), row.status(),
                    row.validUntil().toInstant(ZoneOffset.UTC));
        }
    }
}

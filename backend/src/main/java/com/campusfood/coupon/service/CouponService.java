package com.campusfood.coupon.service;

import com.campusfood.common.DomainException;
import com.campusfood.coupon.mapper.CouponMapper;
import com.campusfood.coupon.model.CouponModels;
import com.campusfood.coupon.model.CouponViews;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
public class CouponService {
    private final CouponMapper mapper;
    private final CouponRateLimiter limiter;
    private final CouponSoldOutMarker soldOut;
    private final TransactionTemplate transaction;

    CouponService(CouponMapper mapper, CouponRateLimiter limiter, CouponSoldOutMarker soldOut,
                  PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.limiter = limiter;
        this.soldOut = soldOut;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public List<CouponViews.Activity> activities(Long merchantId) {
        return mapper.publicActivities(merchantId).stream().map(CouponViews.Activity::from).toList();
    }

    public List<CouponViews.Mine> myCoupons(long userId, Long merchantId) {
        return mapper.myCoupons(userId, merchantId).stream().map(CouponViews.Mine::from).toList();
    }

    public CouponViews.Mine claim(long activityId, long userId) {
        if (activityId <= 0) {
            throw missingActivity();
        }
        limiter.check(activityId, userId);
        if (soldOut.isMarked(activityId)) {
            String state = mapper.claimState(activityId, userId);
            if ("OWNED".equals(state)) {
                return CouponViews.Mine.from(mapper.ownedCoupon(activityId, userId));
            }
            if (!"AVAILABLE".equals(state)) {
                throw rejection(state);
            }
            // 调库存后即使旧标记迟到，也只多一次只读检查，仍以条件扣减为准。
            soldOut.clear(activityId);
        }
        try {
            return transaction.execute(status -> issue(activityId, userId));
        } catch (DomainException rejected) {
            // 条件更新影响 0 行且数据库明确确认售罄。退出事务后补建丢失的标记。
            if ("COUPON_SOLD_OUT".equals(rejected.code())) {
                soldOut.mark(activityId);
            }
            throw rejected;
        } catch (DuplicateKeyException collision) {
            // 插券冲突已退出事务并回滚扣减，重新读取胜者已提交的券。
            var winner = mapper.ownedCoupon(activityId, userId);
            if (winner == null) {
                throw collision;
            }
            return CouponViews.Mine.from(winner);
        }
    }

    private CouponViews.Mine issue(long activityId, long userId) {
        var owned = mapper.ownedCoupon(activityId, userId);
        if (owned != null) {
            return CouponViews.Mine.from(owned);
        }
        if (mapper.takeStock(activityId, userId) == 1) {
            mapper.issue(activityId, userId);
            // 复用插券后的回查，当前事务仍持有活动行锁，无需额外 SELECT。
            var issued = mapper.ownedCoupon(activityId, userId);
            if (issued.remainingStock() == 0) {
                soldOut.mark(activityId);
            }
            return CouponViews.Mine.from(issued);
        }
        // 等待库存行锁期间，本人的另一笔请求可能抢走最后一张。READ COMMITTED 可读到它。
        owned = mapper.ownedCoupon(activityId, userId);
        if (owned != null) {
            return CouponViews.Mine.from(owned);
        }
        throw rejection(mapper.rejectionReason(activityId, userId));
    }

    private DomainException rejection(String reason) {
        return switch (reason == null ? "INACTIVE" : reason) {
            case "INACTIVE" -> missingActivity();
            case "USER_DISABLED" -> DomainException.forbidden();
            case "NOT_STARTED" -> DomainException.conflict("COUPON_NOT_STARTED", "活动尚未开始");
            case "ENDED" -> DomainException.conflict("COUPON_ENDED", "活动已经结束");
            case "SOLD_OUT" -> DomainException.conflict("COUPON_SOLD_OUT", "优惠券已领完");
            default -> DomainException.conflict("COUPON_ACTIVITY_CHANGED", "活动状态已更新，请重试");
        };
    }

    private DomainException missingActivity() {
        return DomainException.notFound("COUPON_ACTIVITY_NOT_FOUND", "优惠券活动不存在");
    }

    public CouponViews.Claim result(String requestId, long userId) {
        CouponModels.Receipt receipt = mapper.ownedReceipt(requestId, userId);
        if (receipt == null) {
            throw DomainException.notFound("COUPON_REQUEST_NOT_FOUND", "领取请求不存在");
        }
        return CouponViews.Claim.from(receipt);
    }
}

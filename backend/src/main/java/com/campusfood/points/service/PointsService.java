package com.campusfood.points.service;

import com.campusfood.order.service.PaymentLookup;
import com.campusfood.points.mapper.PointsMapper;
import com.campusfood.points.model.Points;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;

@Service
public class PointsService {
    private final PaymentLookup payments;
    private final PointsMapper points;

    public PointsService(PaymentLookup payments, PointsMapper points) {
        this.payments = payments;
        this.points = points;
    }

    @Transactional
    public void reconcile(long orderId, long merchantId, long userId) {
        var payment = payments.lock(orderId, merchantId, userId);
        if (payment == null) return;
        long earned = payment.amount().setScale(0, RoundingMode.FLOOR).longValueExact();
        if (earned == 0) return;

        // 先收到退款时同一事务补齐原收支，外部看不到短暂加分。订单和原因唯一，重放不改变余额。
        points.append(userId, orderId, earned, Points.Reason.PAYMENT, payment.paidAt());
        if (payment.refunded()) {
            points.append(userId, orderId, -earned, Points.Reason.REFUND, payment.refundedAt());
        }
    }

    @Transactional(readOnly = true)
    public Points get(long userId) {
        return new Points(points.balance(userId), points.recent(userId));
    }
}

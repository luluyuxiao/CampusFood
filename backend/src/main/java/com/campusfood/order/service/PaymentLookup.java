package com.campusfood.order.service;

import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.Payment;
import com.campusfood.order.model.OrderModels.Status;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentLookup {
    private final OrderMapper orders;

    public PaymentLookup(OrderMapper orders) {
        this.orders = orders;
    }

    /** 与支付和拒单保持相同锁序。两个消费组各自在自己的事务中读取实际结果。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Payment lock(long orderId, long merchantId, long userId) {
        var order = orders.lock(orderId, userId, merchantId);
        if (order == null) {
            throw new IllegalStateException("订单不存在或消息归属不符");
        }
        Payment payment = orders.lockPayment(orderId);
        if (payment == null && order.paidAt() == null
                && (order.status() == Status.CANCELLED || order.status() == Status.PENDING_PAYMENT)) {
            return null;
        }
        if (payment == null || !payment.paidAt().equals(order.paidAt())
                || payment.amount().compareTo(order.total()) != 0 || order.status() == Status.PENDING_PAYMENT
                || payment.refunded() != (order.status() == Status.CANCELLED)
                || payment.refunded() != (payment.refundedAt() != null)) {
            throw new IllegalStateException("订单与支付流水不一致");
        }
        return payment;
    }
}

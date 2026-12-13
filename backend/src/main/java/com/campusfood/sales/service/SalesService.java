package com.campusfood.sales.service;

import com.campusfood.order.service.PaymentLookup;
import com.campusfood.sales.mapper.SalesMapper;
import com.campusfood.sales.model.SalesRecord;
import com.campusfood.sales.model.SalesRecord.Status;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class SalesService {
    private final PaymentLookup payments;
    private final SalesMapper sales;
    private final RankingService ranking;

    public SalesService(PaymentLookup payments, SalesMapper sales, RankingService ranking) {
        this.payments = payments;
        this.sales = sales;
        this.ranking = ranking;
    }

    @Transactional
    public void reconcile(long orderId, long merchantId, long userId) {
        var payment = payments.lock(orderId, merchantId, userId);
        if (payment == null) return;

        // 同一订单串行判断统计状态，事件 ID 不参与业务去重。
        SalesRecord record = sales.lock(orderId);
        if (record == null) {
            record = new SalesRecord(orderId, merchantId, payment.amount(), payment.salesDate(),
                    payment.refunded() ? Status.REFUNDED : Status.COUNTED);
            sales.insert(record);
            // 退款先到时从未增加过销售额，直接落终态，不凭空冲减其他订单。
            if (payment.refunded()) return;
            sales.addOrder(record);
        } else {
            if (record.merchantId() != merchantId || record.amount().compareTo(payment.amount()) != 0
                    || !record.salesDate().equals(payment.salesDate())) {
                throw new IllegalStateException("订单统计与支付流水不一致");
            }
            if (record.status() == Status.REFUNDED || !payment.refunded()) return;
            requireOne(sales.refund(orderId));
            requireOne(sales.subtractOrder(record));
        }

        // 明细是不可变的下单快照。先锁商家日汇总，再按商品类型、ID 固定顺序更新。
        var items = sales.items(orderId);
        if (items.isEmpty()) throw new IllegalStateException("已支付订单缺少商品明细");
        for (var item : items) {
            if (payment.refunded()) {
                requireOne(sales.subtractItem(record, item));
            } else {
                sales.addItem(record, item);
            }
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                ranking.invalidate(merchantId, payment.salesDate());
            }
        });
    }

    private static void requireOne(int rows) {
        if (rows != 1) throw new IllegalStateException("销售冲减失败，缺少原统计或余额不足");
    }
}

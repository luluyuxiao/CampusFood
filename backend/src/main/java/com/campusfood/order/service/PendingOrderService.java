package com.campusfood.order.service;

import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.PendingSummary;
import com.campusfood.order.model.OrderModels.PendingSummaryRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
public class PendingOrderService {
    private final OrderMapper orders;
    private final int overdueAfterSeconds;
    private final int reminderIntervalSeconds;
    private final int pollIntervalSeconds;

    PendingOrderService(OrderMapper orders,
                        @Value("${campusfood.order.overdue-after-seconds:60}") int overdueAfterSeconds,
                        @Value("${campusfood.order.reminder-interval-seconds:60}") int reminderIntervalSeconds,
                        @Value("${campusfood.order.poll-interval-seconds:10}") int pollIntervalSeconds) {
        if (overdueAfterSeconds < 1 || reminderIntervalSeconds < 1 || pollIntervalSeconds < 1) {
            throw new IllegalArgumentException("待接单超时阈值、提醒间隔和补查间隔必须为正数");
        }
        this.orders = orders;
        this.overdueAfterSeconds = overdueAfterSeconds;
        this.reminderIntervalSeconds = reminderIntervalSeconds;
        this.pollIntervalSeconds = pollIntervalSeconds;
    }

    public PendingSummary summary(long merchantId) {
        var rows = orders.pendingSummary(merchantId, overdueAfterSeconds);
        // 即使没有超时单，左侧聚合也会返回一行，右侧的订单 ID 为空。
        var totals = rows.getFirst();
        var ids = rows.stream().map(PendingSummaryRow::overdueOrderId).filter(Objects::nonNull).toList();
        return new PendingSummary(totals.pendingCount(), totals.overdueCount(), totals.oldestWaitingSeconds(),
                ids, overdueAfterSeconds, reminderIntervalSeconds, pollIntervalSeconds);
    }
}

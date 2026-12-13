package com.campusfood.order.service;

import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.DueOrder;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
class OrderExpiryScanner {
    private static final Logger LOG = LoggerFactory.getLogger(OrderExpiryScanner.class);
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES_PER_RUN = 5;
    private final OrderMapper orders;
    private final OrderService orderService;
    private final MeterRegistry metrics;
    private DueOrder cursor;

    OrderExpiryScanner(OrderMapper orders, OrderService orderService, MeterRegistry metrics) {
        this.orders = orders;
        this.orderService = orderService;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${campusfood.order.expiry-scan-ms:5000}")
    void scan() {
        for (int page = 0; page < MAX_PAGES_PER_RUN; page++) {
            List<DueOrder> candidates = orders.due(cursor == null ? null : cursor.expireAt(),
                    cursor == null ? 0 : cursor.id(), PAGE_SIZE);
            for (DueOrder candidate : candidates) {
                try {
                    // 多实例可能选中同一候选，执行时只锁对应订单行，未获状态转换的一方安全退出。
                    if (orderService.expire(candidate.id())) {
                        metrics.counter("campusfood.order.expiry.scan", "outcome", "cancelled").increment();
                    }
                } catch (RuntimeException error) {
                    metrics.counter("campusfood.order.expiry.scan", "outcome", "failed").increment();
                    LOG.warn("Order expiry scan failed for orderId={}", candidate.id(), error);
                }
            }
            cursor = candidates.size() == PAGE_SIZE ? candidates.getLast() : null;
            if (cursor == null) {
                return;
            }
        }
    }
}

package com.campusfood.order.service;

import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.Daily;
import com.campusfood.order.model.OrderModels.DailyOrders;
import com.campusfood.order.model.OrderModels.DailyRevenue;
import com.campusfood.order.model.OrderModels.Stats;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class MerchantStatsService {
    private static final ZoneId CAMPUS_TIME = ZoneId.of("Asia/Shanghai");
    private final OrderMapper orders;

    MerchantStatsService(OrderMapper orders) {
        this.orders = orders;
    }

    @Transactional(readOnly = true)
    public Stats get(long merchantId, int days) {
        LocalDate today = orders.databaseNow().atOffset(ZoneOffset.UTC).atZoneSameInstant(CAMPUS_TIME).toLocalDate();
        LocalDate first = today.minusDays(days - 1L);
        LocalDateTime start = midnightUtc(first);
        LocalDateTime end = midnightUtc(today.plusDays(1));
        var counts = orders.dailyOrders(merchantId, start, end).stream()
                .collect(Collectors.toMap(DailyOrders::date, Function.identity()));
        var revenues = orders.dailyRevenue(merchantId, start, end).stream()
                .collect(Collectors.toMap(DailyRevenue::date, DailyRevenue::revenue));
        var daily = new ArrayList<Daily>(days);
        BigDecimal revenue = BigDecimal.ZERO;
        long orderCount = 0;
        long completedCount = 0;
        for (int offset = 0; offset < days; offset++) {
            LocalDate date = first.plusDays(offset);
            DailyOrders day = counts.getOrDefault(date, new DailyOrders(date, 0, 0));
            BigDecimal dayRevenue = revenues.getOrDefault(date, BigDecimal.ZERO);
            daily.add(new Daily(date, dayRevenue, day.orderCount()));
            orderCount += day.orderCount();
            completedCount += day.completedCount();
            revenue = revenue.add(dayRevenue);
        }
        return new Stats(revenue, orderCount, completedCount, daily, orders.popular(merchantId, start, end));
    }

    private static LocalDateTime midnightUtc(LocalDate date) {
        return date.atStartOfDay(CAMPUS_TIME).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}

package com.campusfood.sales.model;

import java.math.BigDecimal;
import java.time.LocalDate;

public record SalesRecord(long orderId, long merchantId, BigDecimal amount, LocalDate salesDate, Status status) {
    public enum Status { COUNTED, REFUNDED }
}

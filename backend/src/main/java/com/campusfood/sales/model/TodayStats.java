package com.campusfood.sales.model;

import com.campusfood.catalog.model.CatalogModels.Product;
import com.campusfood.catalog.model.CatalogModels.ProductType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public record TodayStats(LocalDate date, BigDecimal revenue, long paidOrders, List<RankedProduct> popular) {
    public record Totals(BigDecimal revenue, long paidOrders) {}

    public record RankedProduct(Product product, long quantity) {}

    public record Score(ProductType type, long id, long quantity) {
        public String member() {
            return type + ":" + id;
        }
    }
}

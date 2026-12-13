package com.campusfood.catalog.model;

import com.campusfood.order.model.OrderModels.ReviewSummary;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;

public final class CatalogModels {
    private CatalogModels() {
    }

    public enum ProductType { DISH, SETMEAL }

    public record Merchant(long id, String name, String description, String address) {
    }

    public record Category(long id, String name, int sort) {
    }

    public record CategoryInput(@NotBlank @Size(max = 60) String name, @NotNull @Min(0) @Max(32767) Integer sort) {
    }

    public record ProductInput(@NotNull ProductType type, @Positive long categoryId,
                               @NotBlank @Size(max = 80) String name, @Size(max = 400) String description,
                               @Size(max = 512) String imageUrl, @NotNull @DecimalMin("0.01")
                               @Digits(integer = 7, fraction = 2) BigDecimal price,
                               @PositiveOrZero @Max(1_000_000) Integer stock, @NotNull Boolean available,
                               @Size(max = 30) List<@NotNull @Valid ItemInput> items,
                               @Min(-1_000_000) @Max(1_000_000) Integer stockDelta) {
    }

    public record ItemInput(@Positive long dishId, @Min(1) @Max(99) int quantity) {
    }

    public record StockInput(@NotNull @Min(-1_000_000) @Max(1_000_000) Integer delta) {
    }

    public record AvailabilityInput(@NotNull Boolean available) {
    }

    public record Item(long dishId, String name, int quantity) {
    }

    public record BundleItem(long setmealId, long dishId, String name, int quantity) {
        public Item item() {
            return new Item(dishId, name, quantity);
        }
    }

    public record ProductRow(long id, ProductType type, long categoryId, String name, String description,
                      String imageUrl, BigDecimal price, int stock, boolean available) {
        public Product product(List<Item> items, List<ReviewSummary> reviews) {
            return new Product(id, type, categoryId, name, description, imageUrl, price, stock, available, items, reviews);
        }
    }

    public record SaleState(long id, int stock, boolean available) {
    }

    public record Product(long id, ProductType type, long categoryId, String name, String description,
                          String imageUrl, BigDecimal price, int stock, boolean available, List<Item> items,
                          List<ReviewSummary> reviews) {
        public Product withSaleState(SaleState state) {
            return new Product(id, type, categoryId, name, description, imageUrl, price, state.stock(), state.available(), items, reviews);
        }
    }
}

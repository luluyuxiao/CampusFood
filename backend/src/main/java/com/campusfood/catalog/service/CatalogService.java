package com.campusfood.catalog.service;

import com.campusfood.catalog.mapper.CatalogMapper;
import com.campusfood.catalog.model.CatalogModels.*;
import com.campusfood.common.DomainException;
import com.campusfood.order.mapper.InventoryMapper;
import com.campusfood.order.model.OrderModels.ItemType;
import com.campusfood.order.model.StockMovement;
import com.campusfood.order.model.StockMovement.ActorType;
import com.campusfood.order.model.StockMovement.Reason;
import com.campusfood.order.service.ReviewService;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CatalogService {
    private final CatalogMapper menu;
    private final CatalogCache cache;
    private final CatalogInvalidator invalidator;
    private final ReviewService reviews;
    private final InventoryMapper inventory;

    public CatalogService(CatalogMapper menu, CatalogCache cache, CatalogInvalidator invalidator, ReviewService reviews,
                          InventoryMapper inventory) {
        this.menu = menu;
        this.cache = cache;
        this.invalidator = invalidator;
        this.reviews = reviews;
        this.inventory = inventory;
    }

    public List<Merchant> merchants() {
        return cache.list(0, "merchants", Merchant.class, menu::merchants);
    }

    public List<Category> publicCategories(long merchantId) {
        requireMerchant(merchantId);
        return cache.list(merchantId, "categories", Category.class, () -> categories(merchantId));
    }

    public List<Category> categories(long merchantId) {
        return menu.categories(merchantId);
    }

    public List<Product> publicProducts(long merchantId, Long categoryId, String keyword, ProductType type) {
        if (categoryId == null) {
            requireMerchant(merchantId);
        } else if (publicCategories(merchantId).stream().noneMatch(category -> category.id() == categoryId)) {
            return List.of();
        }
        List<Product> result = new ArrayList<>();
        String term = clean(keyword);
        for (ProductType selected : selectedTypes(type)) {
            if (!term.isEmpty()) {
                // 搜索直接读取 MySQL 的可售商品，使用查询结果中的库存。
                result.addAll(products(merchantId, categoryId, term, selected, true));
                continue;
            }
            Supplier<List<Product>> load = () -> products(merchantId, categoryId, null, selected, true);
            List<Product> items = cache.list(merchantId, "list:" + selected + ":" + categoryId, Product.class, load);
            if (items.isEmpty()) {
                continue;
            }
            List<Long> ids = items.stream().map(Product::id).toList();
            var states = menu.saleStates(merchantId, selected, ids).stream()
                    .collect(Collectors.toMap(SaleState::id, state -> state));
            items.stream().filter(product -> states.containsKey(product.id()))
                    .map(product -> product.withSaleState(states.get(product.id()))).forEach(result::add);
        }
        return result;
    }

    public Product publicProduct(long merchantId, ProductType type, long id) {
        requireMerchant(merchantId);
        Product cached = cache.value(merchantId, "detail:" + type + ":" + id, Product.class, () -> {
            ProductRow row = menu.product(merchantId, type, id);
            return row == null || !row.available() ? null
                    : row.product(items(merchantId, row), reviews.productReviews(merchantId, type.name(), id));
        });
        if (cached == null) {
            throw missingProduct();
        }
        // 库存变化不触发菜单回填。展示实时可售数，结算仍由订单事务重新检查。
        SaleState state = menu.saleState(merchantId, type, id);
        if (state == null || !state.available()) {
            throw missingProduct();
        }
        return cached.withSaleState(state);
    }

    public List<Product> adminProducts(long merchantId, Long categoryId, String keyword, ProductType type) {
        return selectedTypes(type).stream()
                .flatMap(selected -> products(merchantId, categoryId, keyword, selected, false).stream()).toList();
    }

    @Transactional
    public Category createCategory(long merchantId, CategoryInput input) {
        menu.insertCategory(merchantId, input.name().strip(), input.sort());
        Category category = menu.category(merchantId, menu.lastInsertId());
        invalidator.mark(merchantId);
        return category;
    }

    @Transactional
    public Category updateCategory(long merchantId, long id, CategoryInput input) {
        if (menu.updateCategory(merchantId, id, input.name().strip(), input.sort()) != 1) {
            throw missingCategory();
        }
        invalidator.mark(merchantId);
        return menu.category(merchantId, id);
    }

    @Transactional
    public void deleteCategory(long merchantId, long id) {
        if (menu.deleteCategory(merchantId, id) != 1) {
            throw missingCategory();
        }
        invalidator.mark(merchantId);
    }

    @Transactional
    public Product createProduct(long merchantId, long employeeId, ProductInput raw) {
        ProductInput input = validateProduct(merchantId, raw);
        if (input.stock() == null) {
            throw DomainException.badRequest("STOCK_REQUIRED", "请填写初始可售库存");
        }
        menu.insertProduct(merchantId, input.type(), input);
        long id = menu.lastInsertId();
        inventory.recordMovement(merchantId, ItemType.valueOf(input.type().name()), id, input.stock(),
                Reason.PRODUCT_CREATED, null, ActorType.EMPLOYEE, employeeId);
        if (input.type() == ProductType.SETMEAL) {
            menu.insertBundle(merchantId, id, input.items());
        }
        invalidator.mark(merchantId);
        return adminProduct(merchantId, input.type(), id);
    }

    @Transactional
    public Product updateProduct(long merchantId, long employeeId, ProductType type, long id, ProductInput raw) {
        if (type != raw.type()) {
            throw DomainException.badRequest("PRODUCT_TYPE", "商品类型与路径不一致");
        }
        ProductInput input = validateProduct(merchantId, raw);
        if (menu.updateProduct(merchantId, type, id, input) != 1) {
            throw missingProduct();
        }
        if (type == ProductType.SETMEAL) {
            menu.deleteBundle(merchantId, id);
            menu.insertBundle(merchantId, id, input.items());
        }
        if (input.stockDelta() != null && input.stockDelta() != 0) {
            adjust(merchantId, employeeId, type, id, input.stockDelta());
        }
        invalidator.mark(merchantId);
        return adminProduct(merchantId, type, id);
    }

    @Transactional
    public Product adjustStock(long merchantId, long employeeId, ProductType type, long id, int delta) {
        if (delta == 0) {
            throw DomainException.badRequest("STOCK_DELTA", "库存调整量应为非零整数");
        }
        adjust(merchantId, employeeId, type, id, delta);
        return adminProduct(merchantId, type, id);
    }

    @Transactional
    public Product availability(long merchantId, ProductType type, long id, boolean available) {
        if (menu.updateAvailability(merchantId, type, id, available) != 1) {
            throw missingProduct();
        }
        invalidator.mark(merchantId);
        return adminProduct(merchantId, type, id);
    }

    @Transactional(readOnly = true)
    public List<StockMovement> stockMovements(long merchantId, ProductType type, long id, Long beforeId, int limit) {
        if (menu.saleState(merchantId, type, id) == null) {
            throw missingProduct();
        }
        return inventory.movements(merchantId, ItemType.valueOf(type.name()), id, beforeId, limit);
    }

    private void adjust(long merchantId, long employeeId, ProductType type, long id, int delta) {
        if (menu.adjustStock(merchantId, type, id, delta) == 1) {
            inventory.recordMovement(merchantId, ItemType.valueOf(type.name()), id, delta,
                    Reason.MANUAL_ADJUSTMENT, null, ActorType.EMPLOYEE, employeeId);
            return;
        }
        if (menu.saleState(merchantId, type, id) == null) {
            throw missingProduct();
        }
        throw DomainException.conflict("STOCK_RANGE", "调整后的可售库存需在 0 到 100 万之间");
    }

    private Product adminProduct(long merchantId, ProductType type, long id) {
        ProductRow row = menu.product(merchantId, type, id);
        if (row == null) {
            throw missingProduct();
        }
        return row.product(items(merchantId, row), List.of());
    }

    private List<Product> products(long merchantId, Long categoryId, String keyword, ProductType type, boolean publicOnly) {
        String term = clean(keyword);
        List<ProductRow> rows = menu.products(merchantId, type, categoryId, term.isEmpty() ? null : term, publicOnly);
        Map<Long, List<Item>> bySetmeal = type == ProductType.SETMEAL && !rows.isEmpty()
                ? groupedItems(merchantId, rows.stream().map(ProductRow::id).toList()) : Map.of();
        return rows.stream().map(row -> row.product(bySetmeal.getOrDefault(row.id(), List.of()), List.of())).toList();
    }

    private List<Item> items(long merchantId, ProductRow row) {
        return row.type() == ProductType.DISH ? List.of() : groupedItems(merchantId, List.of(row.id())).getOrDefault(row.id(), List.of());
    }

    private Map<Long, List<Item>> groupedItems(long merchantId, List<Long> ids) {
        Map<Long, List<Item>> grouped = new HashMap<>();
        for (BundleItem item : menu.bundleItems(merchantId, ids)) {
            grouped.computeIfAbsent(item.setmealId(), ignored -> new ArrayList<>()).add(item.item());
        }
        return grouped;
    }

    private ProductInput validateProduct(long merchantId, ProductInput input) {
        if (menu.category(merchantId, input.categoryId()) == null) {
            throw missingCategory();
        }
        List<ItemInput> items = input.items() == null ? List.of() : input.items();
        if (input.type() == ProductType.SETMEAL) {
            List<Long> dishIds = items.stream().map(ItemInput::dishId).distinct().toList();
            if (dishIds.isEmpty() || dishIds.size() != items.size() || menu.ownedDishes(merchantId, dishIds) != dishIds.size()) {
                throw DomainException.badRequest("BUNDLE_ITEMS", "请选择不重复的本店菜品作为套餐内容");
            }
        } else if (!items.isEmpty()) {
            throw DomainException.badRequest("BUNDLE_ITEMS", "只有套餐可以设置组成菜品");
        }
        String image = clean(input.imageUrl());
        if (!image.isEmpty()) {
            validateImage(image);
        }
        return new ProductInput(input.type(), input.categoryId(), input.name().strip(), clean(input.description()),
                image, input.price(), input.stock(), input.available(), items, input.stockDelta());
    }

    private void validateImage(String image) {
        try {
            URI uri = URI.create(image);
            if ((image.startsWith("/") && !image.startsWith("//") && uri.getRawAuthority() == null)
                    || ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null)) {
                return;
            }
        } catch (IllegalArgumentException ignored) {
            // 统一使用业务校验错误返回 URL 输入字段。
        }
        throw DomainException.badRequest("IMAGE_URL", "图片需要使用站内路径或 HTTPS 地址");
    }

    private void requireMerchant(long merchantId) {
        if (!menu.openMerchant(merchantId)) {
            throw DomainException.notFound("MERCHANT_NOT_FOUND", "商家不存在或暂停营业");
        }
    }

    private List<ProductType> selectedTypes(ProductType type) {
        return type == null ? List.of(ProductType.DISH, ProductType.SETMEAL) : List.of(type);
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static DomainException missingProduct() {
        return DomainException.notFound("PRODUCT_NOT_FOUND", "商品不存在或已下架");
    }

    private static DomainException missingCategory() {
        return DomainException.notFound("CATEGORY_NOT_FOUND", "分类不存在");
    }
}

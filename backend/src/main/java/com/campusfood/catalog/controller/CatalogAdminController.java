package com.campusfood.catalog.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.catalog.model.CatalogModels.*;
import com.campusfood.catalog.service.CatalogService;
import com.campusfood.common.ApiResponse;
import com.campusfood.order.model.StockMovement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin")
public class CatalogAdminController {
    private final CatalogService catalog;

    public CatalogAdminController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/categories")
    public ApiResponse<List<Category>> categories() {
        return ApiResponse.success(catalog.categories(RequestUser.staff().merchantId()));
    }

    @PostMapping("/categories")
    public ApiResponse<Category> addCategory(@Valid @RequestBody CategoryInput input) {
        return ApiResponse.success(catalog.createCategory(RequestUser.admin().merchantId(), input));
    }

    @PutMapping("/categories/{id}")
    public ApiResponse<Category> updateCategory(@PathVariable @Positive long id, @Valid @RequestBody CategoryInput input) {
        return ApiResponse.success(catalog.updateCategory(RequestUser.admin().merchantId(), id, input));
    }

    @DeleteMapping("/categories/{id}")
    public ApiResponse<Void> deleteCategory(@PathVariable @Positive long id) {
        catalog.deleteCategory(RequestUser.admin().merchantId(), id);
        return ApiResponse.success(null);
    }

    @GetMapping("/products")
    public ApiResponse<List<Product>> products(@RequestParam(required = false) @Positive Long categoryId,
                                                @RequestParam(required = false) @Size(max = 80) String keyword,
                                                @RequestParam(required = false) ProductType type) {
        return ApiResponse.success(catalog.adminProducts(RequestUser.staff().merchantId(), categoryId, keyword, type));
    }

    @PostMapping("/products")
    public ApiResponse<Product> addProduct(@Valid @RequestBody ProductInput input) {
        var admin = RequestUser.admin();
        return ApiResponse.success(catalog.createProduct(admin.merchantId(), admin.id(), input));
    }

    @PutMapping("/products/{type}/{id}")
    public ApiResponse<Product> updateProduct(@PathVariable ProductType type, @PathVariable @Positive long id,
                                               @Valid @RequestBody ProductInput input) {
        var admin = RequestUser.admin();
        return ApiResponse.success(catalog.updateProduct(admin.merchantId(), admin.id(), type, id, input));
    }

    @PatchMapping("/products/{type}/{id}/stock")
    public ApiResponse<Product> adjustStock(@PathVariable ProductType type, @PathVariable @Positive long id,
                                             @Valid @RequestBody StockInput input) {
        var admin = RequestUser.admin();
        return ApiResponse.success(catalog.adjustStock(admin.merchantId(), admin.id(), type, id, input.delta()));
    }

    @GetMapping("/products/{type}/{id}/stock-movements")
    public ApiResponse<List<StockMovement>> stockMovements(@PathVariable ProductType type,
                                                            @PathVariable @Positive long id,
                                                            @RequestParam(required = false) @Positive Long beforeId,
                                                            @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit) {
        return ApiResponse.success(catalog.stockMovements(RequestUser.staff().merchantId(), type, id, beforeId, limit));
    }

    @PatchMapping("/products/{type}/{id}/availability")
    public ApiResponse<Product> availability(@PathVariable ProductType type, @PathVariable @Positive long id,
                                              @Valid @RequestBody AvailabilityInput input) {
        return ApiResponse.success(catalog.availability(RequestUser.admin().merchantId(), type, id, input.available()));
    }
}

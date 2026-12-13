package com.campusfood.catalog.controller;

import com.campusfood.catalog.model.CatalogModels.*;
import com.campusfood.catalog.service.CatalogService;
import com.campusfood.common.ApiResponse;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/catalog")
public class CatalogController {
    private final CatalogService catalog;

    public CatalogController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/merchants")
    public ApiResponse<List<Merchant>> merchants() {
        return ApiResponse.success(catalog.merchants());
    }

    @GetMapping("/{merchantId}/categories")
    public ApiResponse<List<Category>> categories(@PathVariable @Positive long merchantId) {
        return ApiResponse.success(catalog.publicCategories(merchantId));
    }

    @GetMapping("/{merchantId}/products")
    public ApiResponse<List<Product>> products(@PathVariable @Positive long merchantId,
                                                @RequestParam(required = false) @Positive Long categoryId,
                                                @RequestParam(required = false) @Size(max = 80) String keyword,
                                                @RequestParam(required = false) ProductType type) {
        return ApiResponse.success(catalog.publicProducts(merchantId, categoryId, keyword, type));
    }

    @GetMapping("/{merchantId}/products/{type}/{id}")
    public ApiResponse<Product> product(@PathVariable @Positive long merchantId, @PathVariable ProductType type,
                                        @PathVariable @Positive long id) {
        return ApiResponse.success(catalog.publicProduct(merchantId, type, id));
    }
}

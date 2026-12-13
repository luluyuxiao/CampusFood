package com.campusfood.order.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import com.campusfood.order.model.OrderModels.Cart;
import com.campusfood.order.model.OrderModels.CartInput;
import com.campusfood.order.service.CartService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/cart")
class CartController {
    private final CartService carts;

    CartController(CartService carts) {
        this.carts = carts;
    }

    @GetMapping
    ApiResponse<Cart> get(@RequestParam @Positive long merchantId) {
        return ApiResponse.success(carts.get(RequestUser.user().id(), merchantId));
    }

    @PutMapping("/items")
    ApiResponse<Cart> put(@Valid @RequestBody CartInput input) {
        return ApiResponse.success(carts.put(RequestUser.user().id(), input));
    }

    @DeleteMapping
    ApiResponse<Void> clear(@RequestParam @Positive long merchantId) {
        carts.clear(RequestUser.user().id(), merchantId);
        return ApiResponse.success(null);
    }
}

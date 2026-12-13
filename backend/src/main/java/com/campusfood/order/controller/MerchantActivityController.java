package com.campusfood.order.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import com.campusfood.order.model.OrderModels.Review;
import com.campusfood.order.model.OrderModels.ReviewInput;
import com.campusfood.order.model.OrderModels.ReviewVisibility;
import com.campusfood.order.model.OrderModels.Stats;
import com.campusfood.order.service.MerchantStatsService;
import com.campusfood.order.service.ReviewService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api")
class MerchantActivityController {
    private final ReviewService reviews;
    private final MerchantStatsService stats;

    MerchantActivityController(ReviewService reviews, MerchantStatsService stats) {
        this.reviews = reviews;
        this.stats = stats;
    }

    @PostMapping("/orders/{id}/reviews")
    ApiResponse<Review> review(@PathVariable @Positive long id, @Valid @RequestBody ReviewInput input) {
        return ApiResponse.success(reviews.create(RequestUser.user().id(), id, input));
    }

    @GetMapping("/admin/reviews")
    ApiResponse<List<Review>> list(@RequestParam(required = false) @Positive Long beforeId,
                                   @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit) {
        return ApiResponse.success(reviews.list(RequestUser.staff().merchantId(), beforeId, limit));
    }

    @PatchMapping("/admin/reviews/{id}")
    ApiResponse<Review> visibility(@PathVariable @Positive long id, @Valid @RequestBody ReviewVisibility input) {
        return ApiResponse.success(reviews.setVisible(RequestUser.staff().merchantId(), id, input.visible()));
    }

    @GetMapping("/admin/stats")
    ApiResponse<Stats> stats(@RequestParam(defaultValue = "7") @Min(1) @Max(31) int days) {
        return ApiResponse.success(stats.get(RequestUser.staff().merchantId(), days));
    }
}

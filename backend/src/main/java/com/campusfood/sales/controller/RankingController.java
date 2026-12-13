package com.campusfood.sales.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import com.campusfood.sales.model.TodayStats;
import com.campusfood.sales.model.TodayStats.RankedProduct;
import com.campusfood.sales.service.RankingService;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class RankingController {
    private final RankingService rankings;

    public RankingController(RankingService rankings) {
        this.rankings = rankings;
    }

    @GetMapping("/api/catalog/{merchantId}/ranking/today")
    public ApiResponse<List<RankedProduct>> ranking(@PathVariable @Positive long merchantId) {
        return ApiResponse.success(rankings.today(merchantId));
    }

    @GetMapping("/api/admin/stats/today")
    public ApiResponse<TodayStats> stats() {
        return ApiResponse.success(rankings.overview(RequestUser.staff().merchantId()));
    }
}

package com.campusfood.points.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import com.campusfood.points.model.Points;
import com.campusfood.points.service.PointsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PointsController {
    private final PointsService points;

    PointsController(PointsService points) {
        this.points = points;
    }

    @GetMapping("/api/me/points")
    ApiResponse<Points> mine() {
        return ApiResponse.success(points.get(RequestUser.user().id()));
    }
}

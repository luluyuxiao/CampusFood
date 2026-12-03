package com.campusfood.coupon;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/coupons")
public class CouponController {
    private final CouponService coupons;

    public CouponController(CouponService coupons) {
        this.coupons = coupons;
    }

    @GetMapping("/activities")
    public ApiResponse<List<CouponViews.Activity>> activities(@RequestParam(required = false) Long merchantId) {
        return ApiResponse.success(coupons.activities(merchantId));
    }

    @PostMapping("/activities/{id}/claim")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<CouponViews.Claim> claim(@PathVariable long id) {
        return ApiResponse.success(coupons.claim(id, RequestUser.user().id()));
    }

    @GetMapping("/claims/{requestId}")
    public ApiResponse<CouponViews.Claim> result(@PathVariable UUID requestId) {
        return ApiResponse.success(coupons.result(requestId.toString(), RequestUser.user().id()));
    }

    @GetMapping("/mine")
    public ApiResponse<List<CouponViews.Mine>> myCoupons(@RequestParam(required = false) Long merchantId) {
        return ApiResponse.success(coupons.myCoupons(RequestUser.user().id(), merchantId));
    }
}

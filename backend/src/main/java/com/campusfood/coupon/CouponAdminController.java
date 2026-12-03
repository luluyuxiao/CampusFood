package com.campusfood.coupon;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/admin/coupons/activities")
public class CouponAdminController {
    private final CouponManagement management;

    public CouponAdminController(CouponManagement management) {
        this.management = management;
    }

    @GetMapping
    public ApiResponse<List<CouponViews.Activity>> activities() {
        return ApiResponse.success(management.activities(RequestUser.staff().merchantId()));
    }

    @PostMapping
    public ApiResponse<CouponViews.Activity> publish(@Valid @RequestBody CouponViews.ActivityInput input) {
        return ApiResponse.success(management.publish(RequestUser.admin().merchantId(), input));
    }

    @PatchMapping("/{id}/stock")
    public ApiResponse<CouponViews.Activity> adjust(@PathVariable long id, @Valid @RequestBody CouponViews.StockInput input) {
        return ApiResponse.success(management.adjust(RequestUser.admin().merchantId(), id, input.delta()));
    }

    @PostMapping("/{id}/warm")
    public ApiResponse<CouponViews.Activity> warm(@PathVariable long id) {
        return ApiResponse.success(management.warm(RequestUser.admin().merchantId(), id));
    }
}

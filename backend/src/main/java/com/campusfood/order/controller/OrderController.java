package com.campusfood.order.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.common.ApiResponse;
import com.campusfood.order.model.OrderModels.Checkout;
import com.campusfood.order.model.OrderModels.Order;
import com.campusfood.order.model.OrderModels.PendingSummary;
import com.campusfood.order.model.OrderModels.PickupCode;
import com.campusfood.order.model.OrderModels.PickupInput;
import com.campusfood.order.model.OrderModels.PickupReceipt;
import com.campusfood.order.model.OrderModels.Status;
import com.campusfood.order.model.OrderModels.Transition;
import com.campusfood.order.service.OrderService;
import com.campusfood.order.service.PendingOrderService;
import com.campusfood.order.service.PickupService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api")
class OrderController {
    private final OrderService orders;
    private final PickupService pickups;
    private final PendingOrderService pending;

    OrderController(OrderService orders, PickupService pickups, PendingOrderService pending) {
        this.orders = orders;
        this.pickups = pickups;
        this.pending = pending;
    }

    @PostMapping("/orders")
    ApiResponse<Order> place(@RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") String key,
                             @RequestBody @Valid Checkout checkout) {
        return ApiResponse.success(orders.place(RequestUser.user().id(), key, checkout));
    }

    @GetMapping("/orders")
    ApiResponse<List<Order>> list(@RequestParam(required = false) Status status,
                                 @RequestParam(required = false) @Positive Long beforeId,
                                 @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit) {
        return ApiResponse.success(orders.list(RequestUser.user().id(), null, status, beforeId, limit));
    }

    @GetMapping("/orders/{id}")
    ApiResponse<Order> get(@PathVariable @Positive long id) {
        return ApiResponse.success(orders.get(id, RequestUser.user().id(), null));
    }

    // 回调入口是课程项目的本地模拟，仍要求当前下单用户登录且归属匹配。
    @PostMapping({"/orders/{id}/pay", "/orders/{id}/pay/callback"})
    ApiResponse<Order> pay(@PathVariable @Positive long id) {
        return ApiResponse.success(orders.pay(id, RequestUser.user().id()));
    }

    @PostMapping("/orders/{id}/cancel")
    ApiResponse<Order> cancel(@PathVariable @Positive long id) {
        return ApiResponse.success(orders.cancel(id, RequestUser.user().id()));
    }

    @PostMapping("/orders/{id}/urge")
    ApiResponse<Order> urge(@PathVariable @Positive long id) {
        return ApiResponse.success(orders.urge(id, RequestUser.user().id()));
    }

    @PostMapping("/orders/{id}/pickup-code")
    ResponseEntity<ApiResponse<PickupCode>> pickupCode(@PathVariable @Positive long id) {
        var ticket = pickups.issue(id, RequestUser.user().id());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(ticket));
    }

    @PostMapping("/admin/orders/pickup/redeem")
    ApiResponse<PickupReceipt> redeem(@RequestBody @Valid PickupInput input) {
        var staff = RequestUser.staff();
        return ApiResponse.success(pickups.redeem(staff.merchantId(), staff.id(), input.code(), null));
    }

    @GetMapping("/admin/orders")
    ApiResponse<List<Order>> merchantList(@RequestParam(required = false) Status status,
                                         @RequestParam(required = false) @Positive Long beforeId,
                                         @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit) {
        long merchantId = RequestUser.staff().merchantId();
        return ApiResponse.success(orders.list(null, merchantId, status, beforeId, limit));
    }

    @GetMapping("/admin/orders/pending-summary")
    ResponseEntity<ApiResponse<PendingSummary>> pendingSummary() {
        var summary = pending.summary(RequestUser.staff().merchantId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(summary));
    }

    @GetMapping("/admin/orders/{id}")
    ApiResponse<Order> merchantGet(@PathVariable @Positive long id) {
        long merchantId = RequestUser.staff().merchantId();
        return ApiResponse.success(orders.get(id, null, merchantId));
    }

    @PostMapping("/admin/orders/{id}/transition")
    ApiResponse<Order> transition(@PathVariable @Positive long id, @Valid @RequestBody Transition input) {
        var staff = RequestUser.staff();
        return ApiResponse.success(orders.transition(id, staff.merchantId(), staff.id(), input));
    }
}

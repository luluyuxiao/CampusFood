package com.campusfood.order.service;

import com.campusfood.common.DomainException;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.service.OutboxService;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.PickupCode;
import com.campusfood.order.model.OrderModels.PickupReceipt;
import com.campusfood.order.model.OrderModels.Status;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

import static com.campusfood.order.model.OrderModels.utc;

@Service
public class PickupService {
    private final OrderMapper orders;
    private final OutboxService outbox;
    private final long lifetimeSeconds;
    private final SecureRandom random = new SecureRandom();

    PickupService(OrderMapper orders, OutboxService outbox,
                  @Value("${campusfood.order.pickup-ttl-seconds:120}") long lifetimeSeconds) {
        if (lifetimeSeconds < 1 || lifetimeSeconds > 3600) {
            throw new IllegalArgumentException("pickup-ttl-seconds must be between 1 and 3600");
        }
        this.orders = orders;
        this.outbox = outbox;
        this.lifetimeSeconds = lifetimeSeconds;
    }

    @Transactional
    public PickupCode issue(long id, long userId) {
        var order = orders.lock(id, userId, null);
        if (order == null) {
            throw OrderService.missing();
        }
        if (order.status() != Status.READY) {
            throw OrderService.stateConflict();
        }
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        var expires = orders.databaseNow().plusSeconds(lifetimeSeconds);
        if (orders.setPickupCode(id, userId, digest(code), expires) != 1) {
            throw OrderService.stateConflict();
        }
        return new PickupCode(id, code, utc(expires));
    }

    @Transactional
    public PickupReceipt redeem(long merchantId, long employeeId, String code, Long expectedOrderId) {
        if (code == null || code.isBlank()) {
            throw DomainException.badRequest("PICKUP_CODE_REQUIRED", "请扫描或输入取餐码");
        }
        if (orders.pickupEmployee(merchantId, employeeId) == null) {
            throw DomainException.forbidden();
        }
        byte[] digest = digest(code);
        Long id = expectedOrderId == null ? orders.identifyPickup(digest, merchantId) : expectedOrderId;
        // 通过主键加锁，重新校验摘要与店铺。查找后发生的换码也会被识别。
        var order = id == null ? null : orders.lockPickup(id, merchantId, digest);
        if (order == null) {
            throw DomainException.notFound("PICKUP_CODE_INVALID", "取餐码无效或不属于本店");
        }
        if (order.status() == Status.COMPLETED && order.pickupRedeemedAt() != null) {
            return new PickupReceipt(id, true, utc(order.pickupRedeemedAt()));
        }
        if (order.status() != Status.READY) {
            throw OrderService.stateConflict();
        }
        var now = orders.databaseNow();
        if (orders.redeemPickup(id, employeeId, now) != 1) {
            throw DomainException.conflict("PICKUP_CODE_EXPIRED", "取餐码已过期，请学生重新领取");
        }
        outbox.orderNotification(EventType.ORDER_UPDATED, id, merchantId, order.userId(), Status.COMPLETED.name());
        return new PickupReceipt(id, false, utc(now));
    }

    private static byte[] digest(String code) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

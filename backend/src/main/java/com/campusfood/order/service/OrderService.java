package com.campusfood.order.service;

import com.campusfood.common.DomainException;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.service.OutboxService;
import com.campusfood.order.mapper.CartMapper;
import com.campusfood.order.mapper.InventoryMapper;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.Action;
import com.campusfood.order.model.OrderModels.Checkout;
import com.campusfood.order.model.OrderModels.CouponTerms;
import com.campusfood.order.model.OrderModels.Order;
import com.campusfood.order.model.OrderModels.OrderDetailRow;
import com.campusfood.order.model.OrderModels.OrderDraft;
import com.campusfood.order.model.OrderModels.OrderRow;
import com.campusfood.order.model.OrderModels.PricedLine;
import com.campusfood.order.model.OrderModels.Product;
import com.campusfood.order.model.OrderModels.Status;
import com.campusfood.order.model.OrderModels.Transition;
import com.campusfood.order.model.StockMovement.ActorType;
import com.campusfood.order.model.StockMovement.Reason;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.campusfood.order.model.OrderModels.utc;

@Service
public class OrderService {
    private final OrderMapper orders;
    private final CartMapper cart;
    private final CartService carts;
    private final InventoryMapper inventory;
    private final OutboxService outbox;
    private final PickupService pickups;
    private final long paymentWindowSeconds;

    OrderService(OrderMapper orders, CartMapper cart, CartService carts, InventoryMapper inventory, OutboxService outbox,
                 PickupService pickups, @Value("${campusfood.order.payment-window-seconds:900}") long paymentWindowSeconds) {
        if (paymentWindowSeconds < 1 || paymentWindowSeconds > 86400) {
            throw new IllegalArgumentException("campusfood.order.payment-window-seconds must be between 1 and 86400");
        }
        this.orders = orders;
        this.cart = cart;
        this.carts = carts;
        this.inventory = inventory;
        this.outbox = outbox;
        this.pickups = pickups;
        this.paymentWindowSeconds = paymentWindowSeconds;
    }

    @Transactional
    public Order place(long userId, String requestKey, Checkout checkout) {
        long merchantId = checkout.merchantId();
        carts.lockBuyer(userId);
        OrderRow previous = orders.findRequest(userId, requestKey);
        if (previous != null) {
            if (previous.merchantId() != merchantId || !Objects.equals(previous.couponId(), checkout.couponId())
                    || !previous.remark().equals(checkout.remark())) {
                throw DomainException.conflict("IDEMPOTENCY_KEY_REUSED", "该请求编号已用于其他下单参数");
            }
            return view(previous);
        }

        carts.checkMerchant(merchantId);
        List<PricedLine> lines = reserveCart(userId, merchantId);
        BigDecimal subtotal = lines.stream()
                .map(line -> line.price().multiply(BigDecimal.valueOf(line.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal discount = discount(checkout.couponId(), userId, merchantId, subtotal);
        LocalDateTime now = orders.databaseNow();
        LocalDateTime expires = now.plusSeconds(paymentWindowSeconds);

        orders.insertOrder(new OrderDraft(userId, merchantId, requestKey, checkout.couponId(), subtotal, discount,
                subtotal.subtract(discount), checkout.remark(), now, expires));
        // LAST_INSERT_ID 是连接级状态。MyBatis 在当前 Spring 事务中复用同一条连接。
        long id = orders.insertedId();
        if (checkout.couponId() != null && orders.lockCoupon(checkout.couponId(), userId, id) != 1) {
            throw DomainException.conflict("COUPON_UNAVAILABLE", "优惠券已被占用或过期");
        }
        orders.insertDetails(id, lines);
        for (var line : lines) {
            inventory.recordMovement(merchantId, line.type(), line.productId(), -line.quantity(),
                    Reason.ORDER_RESERVED, id, ActorType.USER, userId);
        }
        cart.clear(userId, merchantId);
        outbox.orderTimeout(id, merchantId, utc(expires));
        return view(orders.find(id));
    }

    private List<PricedLine> reserveCart(long userId, long merchantId) {
        var cartLines = cart.checkoutLines(userId, merchantId);
        if (cartLines.isEmpty()) {
            throw DomainException.conflict("CART_EMPTY", "购物车为空");
        }
        List<PricedLine> lines = new ArrayList<>(cartLines.size());
        // 下单和取消都按 (item_type, item_id) 获取 SKU 行锁。锁内读取价格快照并用库存条件扣减。
        for (var line : cartLines) {
            Product product = inventory.lock(line.type(), line.productId(), merchantId);
            if (product == null || !product.available()) {
                throw DomainException.conflict("PRODUCT_UNAVAILABLE", "购物车中有商品已下架");
            }
            if (inventory.reserve(line.type(), line.productId(), merchantId, line.quantity()) != 1) {
                throw DomainException.conflict("STOCK_INSUFFICIENT", product.name() + "库存不足");
            }
            lines.add(new PricedLine(line.type(), line.productId(), product.name(), product.price(), line.quantity()));
        }
        return lines;
    }

    private BigDecimal discount(Long couponId, long userId, long merchantId, BigDecimal subtotal) {
        if (couponId == null) {
            return BigDecimal.ZERO;
        }
        CouponTerms coupon = orders.coupon(couponId, userId, merchantId);
        if (coupon == null) {
            throw DomainException.conflict("COUPON_UNAVAILABLE", "优惠券不可用");
        }
        if (subtotal.compareTo(coupon.minimum()) < 0) {
            throw DomainException.conflict("COUPON_MINIMUM_NOT_MET", "订单未达到优惠券使用门槛");
        }
        return coupon.amount().min(subtotal);
    }

    @Transactional(readOnly = true)
    public List<Order> list(Long userId, Long merchantId, Status status, Long beforeId, int limit) {
        List<OrderRow> rows = orders.list(userId, merchantId, status, beforeId, limit);
        if (rows.isEmpty()) {
            return List.of();
        }
        var detailsByOrder = orders.details(rows.stream().map(OrderRow::id).toList()).stream()
                .collect(Collectors.groupingBy(OrderDetailRow::orderId,
                        Collectors.mapping(OrderDetailRow::view, Collectors.toList())));
        return rows.stream().map(row -> row.view(detailsByOrder.getOrDefault(row.id(), List.of()))).toList();
    }

    @Transactional(readOnly = true)
    public Order get(long id, Long userId, Long merchantId) {
        OrderRow row = orders.find(id);
        if (row == null || (userId != null && row.userId() != userId)
                || (merchantId != null && row.merchantId() != merchantId)) {
            throw missing();
        }
        return view(row);
    }

    @Transactional
    public Order pay(long id, long userId) {
        OrderRow row = lock(id, userId, null);
        if (row.paidAt() != null) {
            // 模拟支付成功流水与 paid_at 同事务持久化。重复请求包括退款后到达的回调都返回当前状态。
            return view(orders.find(id));
        }
        if (row.status() != Status.PENDING_PAYMENT) {
            throw stateConflict();
        }
        // 锁取得后执行带真实截止时间的 SQL；即使等待锁期间到达截止时间也不能支付。
        if (orders.pay(id) == 0) {
            throw DomainException.conflict("PAYMENT_EXPIRED", "已超过支付截止时间");
        }
        assertChanged(orders.recordPayment(id), "生成支付流水", id);
        if (row.couponId() != null) {
            assertChanged(orders.useCoupon(row.couponId(), id), "核销订单优惠券", id);
        }
        // 同一笔 Outbox 事件由通知、积分、销售三个组在提交后独立处理。
        notify(EventType.NEW_ORDER, row, Status.PAID);
        return view(orders.find(id));
    }

    @Transactional
    public Order cancel(long id, long userId) {
        OrderRow row = lock(id, userId, null);
        if (row.status() == Status.CANCELLED) {
            return view(orders.find(id));
        }
        if (orders.move(id, Status.PENDING_PAYMENT, Status.CANCELLED, "用户取消") != 1) {
            throw stateConflict();
        }
        restore(row, Reason.USER_CANCELLED, ActorType.USER, userId);
        notify(EventType.ORDER_UPDATED, row, Status.CANCELLED);
        return view(orders.find(id));
    }

    @Transactional
    public boolean expire(long id) {
        OrderRow row = orders.lock(id, null, null);
        if (row == null || row.status() != Status.PENDING_PAYMENT || orders.cancelDue(id) == 0) {
            return false;
        }
        // 只有抢到状态更新的事务会退库存和券；后续错误会连同 CANCELLED 一起回滚。
        restore(row, Reason.ORDER_EXPIRED, ActorType.SYSTEM, null);
        notify(EventType.ORDER_UPDATED, row, Status.CANCELLED);
        return true;
    }

    @Transactional
    public Order transition(long id, long merchantId, long employeeId, Transition input) {
        if (input.action() == Action.COMPLETE) {
            pickups.redeem(merchantId, employeeId, input.pickupCode(), id);
            return view(orders.find(id));
        }
        OrderRow row = lock(id, null, merchantId);
        var action = input.action();
        if (row.status() == action.to() && (action.to() != Status.CANCELLED || row.paidAt() != null)) {
            return view(orders.find(id));
        }
        String reason = null;
        if (action.to() == Status.CANCELLED) {
            reason = input.reason() == null || input.reason().isBlank() ? "商家拒单" : input.reason().strip();
        }
        if (orders.move(id, action.from(), action.to(), reason) != 1) {
            throw stateConflict();
        }
        if (action.to() == Status.CANCELLED) {
            restore(row, Reason.MERCHANT_REJECTED, ActorType.EMPLOYEE, employeeId);
            assertChanged(orders.refundPayment(id), "退款模拟支付流水", id);
        }
        notify(EventType.ORDER_UPDATED, row, action.to());
        return view(orders.find(id));
    }

    @Transactional
    public Order urge(long id, long userId) {
        OrderRow row = lock(id, userId, null);
        if (row.status() != Status.PAID && row.status() != Status.PREPARING) {
            throw stateConflict();
        }
        if (orders.urge(id) != 1) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "URGE_TOO_FREQUENT", "一分钟后可再次催单");
        }
        notify(EventType.ORDER_URGED, row, row.status());
        return view(orders.find(id));
    }

    private void restore(OrderRow row, Reason reason, ActorType actorType, Long actorId) {
        for (var detail : orders.details(List.of(row.id()))) {
            assertChanged(inventory.restore(detail.type(), detail.productId(), row.merchantId(), detail.quantity()),
                    "恢复商品库存", row.id());
            inventory.recordMovement(row.merchantId(), detail.type(), detail.productId(), detail.quantity(),
                    reason, row.id(), actorType, actorId);
        }
        if (row.couponId() != null) {
            String previousStatus = row.paidAt() == null ? "LOCKED" : "USED";
            assertChanged(orders.releaseCoupon(row.couponId(), row.id(), previousStatus), "退回优惠券", row.id());
        }
    }

    private void notify(EventType event, OrderRow row, Status status) {
        outbox.orderNotification(event, row.id(), row.merchantId(), row.userId(), status.name());
    }

    private OrderRow lock(long id, Long userId, Long merchantId) {
        OrderRow row = orders.lock(id, userId, merchantId);
        if (row == null) {
            throw missing();
        }
        return row;
    }

    private Order view(OrderRow row) {
        return row.view(orders.details(List.of(row.id())).stream().map(OrderDetailRow::view).toList());
    }

    static DomainException missing() {
        return DomainException.notFound("ORDER_NOT_FOUND", "订单不存在");
    }

    static DomainException stateConflict() {
        return DomainException.conflict("ORDER_STATE_CONFLICT", "当前订单状态不允许此操作");
    }

    private static void assertChanged(int count, String operation, long id) {
        if (count != 1) {
            throw new IllegalStateException(operation + "时发现关联记录状态异常，订单 " + id);
        }
    }
}

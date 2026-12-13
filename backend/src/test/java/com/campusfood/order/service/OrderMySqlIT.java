package com.campusfood.order.service;

import com.campusfood.catalog.mapper.CatalogMapper;
import com.campusfood.catalog.model.CatalogModels.ItemInput;
import com.campusfood.catalog.model.CatalogModels.ProductInput;
import com.campusfood.catalog.model.CatalogModels.ProductType;
import com.campusfood.catalog.service.CatalogCache;
import com.campusfood.catalog.service.CatalogInvalidator;
import com.campusfood.catalog.service.CatalogService;
import com.campusfood.common.DomainException;
import com.campusfood.messaging.mapper.OutboxMapper;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.service.OutboxService;
import com.campusfood.order.mapper.CartMapper;
import com.campusfood.order.mapper.InventoryMapper;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.mapper.ReviewMapper;
import com.campusfood.order.model.OrderModels.Action;
import com.campusfood.order.model.OrderModels.CartInput;
import com.campusfood.order.model.OrderModels.Checkout;
import com.campusfood.order.model.OrderModels.ItemType;
import com.campusfood.order.model.OrderModels.PickupReceipt;
import com.campusfood.order.model.OrderModels.ReviewInput;
import com.campusfood.order.model.OrderModels.Status;
import com.campusfood.order.model.OrderModels.Transition;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@SpringJUnitConfig(OrderMySqlIT.Config.class)
@Testcontainers(disabledWithoutDocker = true)
class OrderMySqlIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.44")
            .withDatabaseName("campusfood_order_it")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true")
            .withUrlParam("allowPublicKeyRetrieval", "true");

    @Autowired JdbcTemplate jdbc;
    @Autowired CartService carts;
    @Autowired PickupService pickups;
    @Autowired OrderService orders;
    @Autowired OrderMapper orderMapper;
    @Autowired OutboxService outbox;
    @Autowired ReviewService reviews;
    @Autowired MerchantStatsService stats;
    @Autowired CatalogService catalog;

    private final List<Long> buyerIds = new ArrayList<>();
    private Long merchantId;
    private long productId;
    private long categoryId;
    private long stockEmployeeId;
    private Long activityId;
    private Long otherMerchantId;

    @Test
    void onlyThreeCheckoutsCommitWhenTwelveBuyersRace() throws Exception {
        stockFixture(3);
        List<Callable<String>> attempts = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            long buyer = buyerWithCart();
            attempts.add(() -> {
                try {
                    orders.place(buyer, UUID.randomUUID().toString(), checkout(null));
                    return "COMMITTED";
                } catch (DomainException exception) {
                    return exception.code();
                }
            });
        }

        var outcomes = race(attempts);
        assertEquals(3, outcomes.stream().filter("COMMITTED"::equals).count());
        assertEquals(9, outcomes.stream().filter("STOCK_INSUFFICIENT"::equals).count());
        assertEquals(0, stock());
        assertEquals(3, number("SELECT COUNT(*) FROM orders WHERE merchant_id = ?", merchantId));
        assertEquals(9, number("SELECT COUNT(*) FROM shopping_cart WHERE merchant_id = ?", merchantId));
    }

    @Test
    void duplicateCheckoutAndPaymentShareOneOrderAndOnePayment() throws Exception {
        stockFixture(2);
        long buyer = buyerWithCart();
        String key = UUID.randomUUID().toString();
        Callable<Long> checkout = () -> orders.place(buyer, key, checkout(null)).id();
        var ids = race(List.of(checkout, checkout));
        assertEquals(ids.getFirst(), ids.getLast());
        assertEquals(1, stock());
        long id = ids.getFirst();
        assertEquals(1, number("SELECT COUNT(*) FROM orders WHERE merchant_id = ?", merchantId));
        assertEquals(1, number("SELECT COUNT(*) FROM inventory_movement WHERE order_id = ?", id));
        assertEquals(1, timeouts(id));

        Callable<Status> pay = () -> orders.pay(id, buyer).status();
        assertEquals(List.of(Status.PAID, Status.PAID), race(List.of(pay, pay)));
        makeDue(id);
        assertFalse(orders.expire(id));
        assertEquals(1, stock());
        assertEquals(1, number("SELECT COUNT(*) FROM payment_record WHERE order_id = ?", id));
    }

    @Test
    void checkoutRetryExpiryAndStockCountExplainEveryPortion() {
        stockFixture(100);
        long buyer = buyerWithCart();
        carts.put(buyer, new CartInput(merchantId, ItemType.DISH, productId, 2));
        String key = UUID.randomUUID().toString();

        // 忽略第一次成功返回的对象，用原请求号从空购物车发起重试。
        orders.place(buyer, key, checkout(null));
        long id = jdbc.queryForObject("SELECT id FROM orders WHERE user_id = ? AND request_key = ?", Long.class, buyer, key);
        assertEquals(98, stock());
        assertEquals(id, orders.place(buyer, key, checkout(null)).id());
        assertEquals(1, number("SELECT COUNT(*) FROM orders WHERE user_id = ?", buyer));
        assertEquals(98, stock());
        assertEquals(1, timeouts(id));
        var creation = new Movement(100, 100, "PRODUCT_CREATED", null, "EMPLOYEE", stockEmployeeId);
        var reserve = new Movement(-2, 98, "ORDER_RESERVED", id, "USER", buyer);
        assertEquals(List.of(creation, reserve), movements("DISH"));

        makeDue(id);
        assertTrue(orders.expire(id));
        assertFalse(orders.expire(id));
        assertEquals(Status.CANCELLED, orders.cancel(id, buyer).status());
        assertEquals(100, stock());
        var release = new Movement(2, 100, "ORDER_EXPIRED", id, "SYSTEM", null);
        assertEquals(List.of(creation, reserve, release), movements("DISH"));

        catalog.adjustStock(merchantId, stockEmployeeId, ProductType.DISH, productId, -3);
        assertEquals(97, stock());
        assertEquals(List.of(creation, reserve, release,
                new Movement(-3, 97, "MANUAL_ADJUSTMENT", null, "EMPLOYEE", stockEmployeeId)), movements("DISH"));
    }

    @Test
    void changedIntentCannotReuseKeyAndAnExplicitNewPurchaseCanCommit() {
        stockFixture(5);
        long buyer = buyerWithCart();
        String key = UUID.randomUUID().toString();
        long first = orders.place(buyer, key, checkout(null)).id();
        carts.put(buyer, new CartInput(merchantId, ItemType.DISH, productId, 2));
        for (Checkout changed : List.of(new Checkout(merchantId, null, "不要葱"), checkout(999L),
                new Checkout(merchantId + 1, null, ""))) {
            assertEquals("IDEMPOTENCY_KEY_REUSED", assertThrows(DomainException.class,
                    () -> orders.place(buyer, key, changed)).code());
        }
        assertEquals(first, orders.place(buyer, key, checkout(null)).id());
        assertEquals(2, number("SELECT quantity FROM shopping_cart WHERE user_id = ?", buyer));
        long second = orders.place(buyer, UUID.randomUUID().toString(), checkout(null)).id();
        assertNotEquals(first, second);
        assertEquals(2, stock());
        assertEquals(2, number("SELECT COUNT(*) FROM orders WHERE user_id = ?", buyer));
        assertEquals(1, timeouts(first));
        assertEquals(1, timeouts(second));
        assertEquals(List.of(5, -1, -2), movements("DISH").stream().map(Movement::delta).toList());
    }

    @Test
    void cancelAndTwoExpiryWorkersShareOneReleaseEvenWithDifferentReasons() throws Exception {
        stockFixture(100);
        long buyer = buyerWithCart();
        carts.put(buyer, new CartInput(merchantId, ItemType.DISH, productId, 2));
        long id = orders.place(buyer, UUID.randomUUID().toString(), checkout(null)).id();
        makeDue(id);

        race(List.<Callable<Boolean>>of(() -> orders.expire(id), () -> orders.expire(id), () -> {
            assertEquals(Status.CANCELLED, orders.cancel(id, buyer).status());
            return true;
        }));
        assertEquals(100, stock());
        assertEquals(Status.CANCELLED, orders.get(id, buyer, null).status());
        var entries = movements("DISH");
        assertEquals(List.of(100, 98, 100), entries.stream().map(Movement::stockAfter).toList());
        assertEquals(List.of(100, -2, 2), entries.stream().map(Movement::delta).toList());
        Movement won = entries.getLast();
        boolean timedOut = won.reason().equals("ORDER_EXPIRED");
        assertEquals(timedOut ? new Movement(2, 100, "ORDER_EXPIRED", id, "SYSTEM", null)
                : new Movement(2, 100, "USER_CANCELLED", id, "USER", buyer), won);
        // 即使后来另一个调用方试图写入不同原因，数据库的 RELEASE 唯一键也会拒绝。
        assertThrows(DuplicateKeyException.class, () -> jdbc.update("""
                INSERT INTO inventory_movement
                   (merchant_id, item_type, item_id, delta, stock_after, reason, order_id, actor_type, actor_id, created_at)
                VALUES (?, 'DISH', ?, 2, 100, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                """, merchantId, productId, timedOut ? "USER_CANCELLED" : "ORDER_EXPIRED", id,
                timedOut ? "USER" : "SYSTEM", timedOut ? buyer : null));
    }

    @Test
    void databaseRejectingLedgerInsertsRollsBackPlacementAndExpiry() {
        stockFixture(100);
        long buyer = buyerWithCart();
        carts.put(buyer, new CartInput(merchantId, ItemType.DISH, productId, 2));
        long couponId = coupon(buyer);
        String key = UUID.randomUUID().toString();

        // 仅在隔离的 Testcontainers 数据库中用临时 CHECK 制造真实 INSERT 失败。
        jdbc.execute("ALTER TABLE inventory_movement ADD CONSTRAINT it_fail_reserve CHECK (reason <> 'ORDER_RESERVED')");
        try {
            var failure = assertThrows(DataAccessException.class, () -> orders.place(buyer, key, checkout(couponId)));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("it_fail_reserve"));
            assertEquals(100, stock());
            assertEquals(1, movements("DISH").size());
            assertEquals(0, number("SELECT COUNT(*) FROM orders WHERE user_id = ?", buyer));
            assertEquals(0, number("SELECT COUNT(*) FROM message_outbox WHERE merchant_id = ?", merchantId));
            assertEquals(2, number("SELECT quantity FROM shopping_cart WHERE user_id = ?", buyer));
            assertEquals("AVAILABLE", couponStatus(couponId));
        } finally {
            jdbc.execute("ALTER TABLE inventory_movement DROP CHECK it_fail_reserve");
        }

        long id = orders.place(buyer, key, checkout(couponId)).id();
        makeDue(id);
        jdbc.execute("ALTER TABLE inventory_movement ADD CONSTRAINT it_fail_release CHECK (reason <> 'ORDER_EXPIRED')");
        try {
            var failure = assertThrows(DataAccessException.class, () -> orders.expire(id));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("it_fail_release"));
            assertEquals(Status.PENDING_PAYMENT, orders.get(id, buyer, null).status());
            assertEquals(98, stock());
            assertEquals(2, movements("DISH").size());
            assertEquals(1, timeouts(id));
            assertEquals(1, number("SELECT COUNT(*) FROM message_outbox WHERE business_id = ?", id));
            assertEquals("LOCKED", couponStatus(couponId));
        } finally {
            jdbc.execute("ALTER TABLE inventory_movement DROP CHECK it_fail_release");
        }
        assertTrue(orders.expire(id));
        assertEquals(100, stock());
        assertEquals(3, movements("DISH").size());
        assertEquals("AVAILABLE", couponStatus(couponId));
    }

    @Test
    void equalNumericDishAndSetmealIdsKeepSeparateMovements() {
        stockFixture(7);
        jdbc.update("""
                INSERT INTO setmeal (id, merchant_id, category_id, name, price, stock)
                VALUES (?, ?, ?, '同号套餐', 15.00, 4)
                """, productId, merchantId, categoryId);
        long buyer = buyerWithCart();
        carts.put(buyer, new CartInput(merchantId, ItemType.SETMEAL, productId, 2));
        long id = orders.place(buyer, UUID.randomUUID().toString(), checkout(null)).id();
        orders.pay(id, buyer);
        var reject = new Transition(Action.REJECT, "原料不足", null);
        orders.transition(id, merchantId, stockEmployeeId, reject);
        orders.transition(id, merchantId, stockEmployeeId, reject);
        assertEquals(List.of(new Movement(-2, 2, "ORDER_RESERVED", id, "USER", buyer),
                new Movement(2, 4, "MERCHANT_REJECTED", id, "EMPLOYEE", stockEmployeeId)), movements("SETMEAL"));
        var dish = movements("DISH");
        assertEquals(3, dish.size());
        assertEquals(new Movement(-1, 6, "ORDER_RESERVED", id, "USER", buyer), dish.get(1));
        assertEquals(new Movement(1, 7, "MERCHANT_REJECTED", id, "EMPLOYEE", stockEmployeeId), dish.getLast());
        assertEquals(7, stock());
        assertEquals(4, number("SELECT stock FROM setmeal WHERE id = ?", productId));
    }

    @Test
    void concurrentRestocksBySameEmployeeAreBothRecordedWithTheirCommittedBalances() throws Exception {
        stockFixture(100);
        Callable<Integer> replenish = () -> catalog.adjustStock(merchantId, stockEmployeeId, ProductType.DISH, productId, 10).stock();
        race(List.of(replenish, replenish));
        assertEquals(120, stock());
        assertEquals(List.of(new Movement(100, 100, "PRODUCT_CREATED", null, "EMPLOYEE", stockEmployeeId),
                new Movement(10, 110, "MANUAL_ADJUSTMENT", null, "EMPLOYEE", stockEmployeeId),
                new Movement(10, 120, "MANUAL_ADJUSTMENT", null, "EMPLOYEE", stockEmployeeId)), movements("DISH"));
    }

    @Test
    void menuEditsLogOnlyTheExplicitBundleStockChange() {
        stockFixture(100);
        var components = List.of(new ItemInput(productId, 2));
        long setmeal = catalog.createProduct(merchantId, stockEmployeeId, new ProductInput(ProductType.SETMEAL,
                categoryId, "双份套餐", "", "", BigDecimal.TEN, 8, true, components, null)).id();
        var metadataEdit = new ProductInput(ProductType.SETMEAL, categoryId, "双人套餐", "", "", BigDecimal.TEN,
                null, true, components, null);
        catalog.updateProduct(merchantId, stockEmployeeId, ProductType.SETMEAL, setmeal, metadataEdit);
        var restock = new ProductInput(ProductType.SETMEAL, categoryId, "双人套餐", "", "", BigDecimal.TEN,
                null, true, components, 10);
        catalog.updateProduct(merchantId, stockEmployeeId, ProductType.SETMEAL, setmeal, restock);
        var history = catalog.stockMovements(merchantId, ProductType.SETMEAL, setmeal, null, 10);
        assertEquals(2, history.size());
        assertEquals("MANUAL_ADJUSTMENT", history.getFirst().reason().name());
        assertEquals(10, history.getFirst().delta());
        assertEquals(18, history.getFirst().stockAfter());
        assertEquals(stockEmployeeId, history.getFirst().actorId());
        assertEquals("PRODUCT_CREATED", history.getLast().reason().name());
        assertEquals(8, history.getLast().delta());
        assertEquals(8, history.getLast().stockAfter());
        assertEquals(100, stock());
        assertEquals(1, movements("DISH").size());
    }

    private record Movement(int delta, int stockAfter, String reason, Long orderId, String actorType, Long actorId) {}

    private List<Movement> movements(String type) {
        return jdbc.query("""
                SELECT delta, stock_after, reason, order_id, actor_type, actor_id FROM inventory_movement
                WHERE merchant_id = ? AND item_type = ? AND item_id = ? ORDER BY id
                """, (row, index) -> new Movement(row.getInt("delta"), row.getInt("stock_after"),
                row.getString("reason"), row.getObject("order_id", Long.class), row.getString("actor_type"),
                row.getObject("actor_id", Long.class)), merchantId, type, productId);
    }

    private int timeouts(long orderId) {
        return number("SELECT COUNT(*) FROM message_outbox WHERE business_id = ? AND event_type = 'ORDER_TIMEOUT'", orderId);
    }

    @Test
    void deadlineRejectsPaymentAndDuplicateCancellationRestoresInventoryAndCouponOnce() throws Exception {
        stockFixture(1);
        long buyer = buyerWithCart();
        long couponId = coupon(buyer);
        long orderId = orders.place(buyer, UUID.randomUUID().toString(), checkout(couponId)).id();
        assertEquals("LOCKED", couponStatus(couponId));
        makeDue(orderId);

        List<Callable<String>> attempts = List.of(
                () -> {
                    try {
                        return orders.pay(orderId, buyer).status().name();
                    } catch (DomainException exception) {
                        return exception.code();
                    }
                },
                () -> Boolean.toString(orders.expire(orderId)));
        var results = race(attempts);

        assertTrue(List.of("PAYMENT_EXPIRED", "ORDER_STATE_CONFLICT").contains(results.getFirst()));
        assertEquals("true", results.getLast());
        assertFalse(orders.expire(orderId));
        assertEquals(Status.CANCELLED, orders.cancel(orderId, buyer).status());
        assertEquals(0, number("SELECT COUNT(*) FROM payment_record WHERE order_id = ?", orderId));
        assertEquals(1, stock());
        assertEquals("AVAILABLE", couponStatus(couponId));
    }

    @Test
    void paymentAndTimeoutWaitingForTheSameRowRecheckTheClockAfterTheDeadline() throws Exception {
        stockFixture(1);
        long buyer = buyerWithCart();
        long coupon = coupon(buyer);
        long id = orders.place(buyer, UUID.randomUUID().toString(), checkout(coupon)).id();
        var started = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2);
             var heldLock = jdbc.getDataSource().getConnection()) {
            heldLock.setAutoCommit(false);
            try (var deadline = heldLock.prepareStatement(
                    "UPDATE orders SET expire_at = UTC_TIMESTAMP(6) + INTERVAL 1 SECOND WHERE id = ?")) {
                deadline.setLong(1, id);
                assertEquals(1, deadline.executeUpdate());
            }
            var pay = pool.submit(() -> {
                started.countDown();
                try {
                    return orders.pay(id, buyer).status().name();
                } catch (DomainException error) {
                    return error.code();
                }
            });
            var expire = pool.submit(() -> {
                started.countDown();
                return orders.expire(id);
            });
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                // 两个请求已经启动，由持锁连接等待数据库到达同一个真实截止点。
                try (var wait = heldLock.prepareStatement("""
                        SELECT SLEEP(GREATEST(0, TIMESTAMPDIFF(MICROSECOND, UTC_TIMESTAMP(6), expire_at)) / 1000000)
                        FROM orders WHERE id = ?
                        """)) {
                    wait.setLong(1, id);
                    wait.executeQuery().close();
                }
                heldLock.commit();
            } finally {
                heldLock.rollback();
            }
            assertTrue(List.of("PAYMENT_EXPIRED", "ORDER_STATE_CONFLICT").contains(pay.get(10, TimeUnit.SECONDS)));
            assertTrue(expire.get(10, TimeUnit.SECONDS));
        }
        assertFalse(orders.expire(id));
        assertEquals(1, stock());
        assertEquals("AVAILABLE", couponStatus(coupon));
        assertEquals(0, number("SELECT COUNT(*) FROM payment_record WHERE order_id = ?", id));
    }

    @Test
    void failureAfterRestoringResourcesRollsEverythingBackAndScannerRecovers() {
        stockFixture(1);
        long buyer = buyerWithCart();
        long couponId = coupon(buyer);
        long id = orders.place(buyer, UUID.randomUUID().toString(), checkout(couponId)).id();
        assertFalse(orders.expire(id));
        makeDue(id);
        doThrow(new IllegalStateException("injected outbox write failure"))
                .when(outboxMock()).orderNotification(eq(EventType.ORDER_UPDATED), eq(id), eq(merchantId.longValue()),
                        eq(buyer), any());

        assertThrows(IllegalStateException.class, () -> orders.expire(id));
        assertEquals(Status.PENDING_PAYMENT, orders.get(id, buyer, null).status());
        assertEquals(0, stock());
        assertEquals("LOCKED", couponStatus(couponId));

        reset(outboxMock());
        // 直接运行生产扫描任务，验证消息延迟时仍能释放资源。
        var meter = new SimpleMeterRegistry();
        try {
            new OrderExpiryScanner(orderMapper, orders, meter).scan();
            assertEquals(1.0, meter.counter("campusfood.order.expiry.scan", "outcome", "cancelled").count());
        } finally {
            meter.close();
        }
        assertEquals(Status.CANCELLED, orders.get(id, buyer, null).status());
        assertEquals(1, stock());
        assertEquals("AVAILABLE", couponStatus(couponId));
        assertFalse(orders.expire(id));
    }

    @Test
    void completedOrdersCanBeReviewedAndRefundsAreExcludedFromRevenue() {
        stockFixture(2);
        long buyer = buyerWithCart();
        var order = orders.place(buyer, UUID.randomUUID().toString(), checkout(null));
        long id = order.id();
        jdbc.update("UPDATE dish SET price = 12.00 WHERE id = ?", productId);
        assertEquals(new BigDecimal("10.00"), orders.get(id, buyer, null).total());
        assertThrows(DomainException.class, () -> orders.get(id, null, merchantId + 1));
        long detailId = order.details().getFirst().id();
        var input = new ReviewInput(detailId, 5, "按时出餐");
        assertThrows(DomainException.class, () -> reviews.create(buyer, id, input));

        orders.pay(id, buyer);
        long employee = employee(merchantId, "STAFF");
        orders.transition(id, merchantId, employee, new Transition(Action.ACCEPT, null, null));
        orders.transition(id, merchantId, employee, new Transition(Action.READY, null, null));
        String code = pickups.issue(id, buyer).code();
        orders.transition(id, merchantId, employee, new Transition(Action.COMPLETE, null, code));
        long reviewId = reviews.create(buyer, id, input).id();
        assertEquals(reviewId, reviews.create(buyer, id, input).id());
        assertEquals(5, reviews.productReviews(merchantId, "DISH", productId).getFirst().rating());
        assertFalse(reviews.setVisible(merchantId, reviewId, false).visible());
        assertTrue(reviews.productReviews(merchantId, "DISH", productId).isEmpty());
        assertTrue(orders.get(id, buyer, null).details().getFirst().reviewed());

        long otherBuyer = buyerWithCart();
        long couponId = coupon(otherBuyer);
        long rejected = orders.place(otherBuyer, UUID.randomUUID().toString(), checkout(couponId)).id();
        orders.pay(rejected, otherBuyer);
        assertEquals("USED", couponStatus(couponId));
        orders.transition(rejected, merchantId, employee, new Transition(Action.REJECT, "售罄", null));
        assertEquals(Status.CANCELLED, orders.pay(rejected, otherBuyer).status());
        assertEquals("REFUNDED", jdbc.queryForObject(
                "SELECT status FROM payment_record WHERE order_id = ?", String.class, rejected));
        assertEquals("AVAILABLE", couponStatus(couponId));
        assertEquals(1, stock());

        var overview = stats.get(merchantId, 7);
        assertEquals(new BigDecimal("10.00"), overview.revenue());
        assertEquals(2, overview.orderCount());
        assertEquals(1, overview.completedCount());
        assertEquals(1, overview.popular().getFirst().quantity());
    }

    @Test
    void parallelRedemptionsRecordOneEmployeeAndReplayTheOriginalReceipt() throws Exception {
        stockFixture(1);
        long buyer = buyerWithCart();
        long first = employee(merchantId, "STAFF");
        long second = employee(merchantId, "STAFF");
        long id = readyOrder(buyer, first);
        String code = pickups.issue(id, buyer).code();
        List<PickupReceipt> receipts = race(List.of(
                () -> pickups.redeem(merchantId, first, code, null),
                () -> pickups.redeem(merchantId, second, code, null)));
        assertEquals(1, receipts.stream().filter(receipt -> !receipt.alreadyPickedUp()).count());
        assertEquals(receipts.getFirst().redeemedAt(), receipts.getLast().redeemedAt());
        long winner = receipts.getFirst().alreadyPickedUp() ? second : first;
        assertEquals(winner, number("SELECT pickup_employee_id FROM orders WHERE id = ?", id));
        assertEquals(Status.COMPLETED, orders.get(id, buyer, null).status());
        verify(outboxMock()).orderNotification(EventType.ORDER_UPDATED, id, merchantId, buyer, "COMPLETED");
        jdbc.update("UPDATE orders SET pickup_expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = ?", id);
        assertTrue(pickups.redeem(merchantId, first, code, null).alreadyPickedUp());
    }

    @Test
    void ownerRotationExpiryAndMerchantScopeProtectReadyOrder() {
        stockFixture(2);
        long buyer = buyerWithCart();
        long otherBuyer = buyerWithCart();
        long staff = employee(merchantId, "STAFF");
        long id = readyOrder(buyer, staff);
        long otherOrder = readyOrder(otherBuyer, staff);
        var token = pickups.issue(id, buyer);
        assertEquals(43, token.code().length());
        assertEquals("ORDER_NOT_FOUND", assertThrows(DomainException.class, () -> pickups.issue(id, otherBuyer)).code());
        assertEquals("PICKUP_CODE_INVALID", assertThrows(DomainException.class,
                () -> pickups.redeem(merchantId, staff, "wrong", null)).code());
        assertEquals("PICKUP_CODE_REQUIRED", assertThrows(DomainException.class,
                () -> orders.transition(id, merchantId, staff, new Transition(Action.COMPLETE, null, null))).code());
        assertEquals("PICKUP_CODE_INVALID", assertThrows(DomainException.class,
                () -> orders.transition(otherOrder, merchantId, staff, new Transition(Action.COMPLETE, null, token.code()))).code());

        otherMerchantId = insert("INSERT INTO merchant (name) VALUES (?)", "other-" + UUID.randomUUID());
        long outsider = employee(otherMerchantId, "STAFF");
        assertEquals("PICKUP_CODE_INVALID", assertThrows(DomainException.class,
                () -> pickups.redeem(otherMerchantId, outsider, token.code(), null)).code());
        jdbc.update("UPDATE orders SET pickup_expires_at = UTC_TIMESTAMP(6) WHERE id = ?", id);
        assertEquals("PICKUP_CODE_EXPIRED", assertThrows(DomainException.class,
                () -> pickups.redeem(merchantId, staff, token.code(), null)).code());
        var next = pickups.issue(id, buyer);
        assertEquals("PICKUP_CODE_INVALID", assertThrows(DomainException.class,
                () -> pickups.redeem(merchantId, staff, token.code(), null)).code());
        assertEquals(Status.READY, orders.get(id, buyer, null).status());
        assertEquals(Status.READY, orders.get(otherOrder, otherBuyer, null).status());

        doThrow(new IllegalStateException("injected notification failure"))
                .when(outboxMock()).orderNotification(EventType.ORDER_UPDATED, id, merchantId, buyer, "COMPLETED");
        assertThrows(IllegalStateException.class, () -> pickups.redeem(merchantId, staff, next.code(), null));
        assertEquals(Status.READY, orders.get(id, buyer, null).status());
        assertEquals(0, number("SELECT COUNT(*) FROM orders WHERE id = ? AND pickup_redeemed_at IS NOT NULL", id));
        reset(outboxMock());
        assertFalse(pickups.redeem(merchantId, staff, next.code(), null).alreadyPickedUp());
    }

    private long readyOrder(long buyer, long staff) {
        long id = orders.place(buyer, UUID.randomUUID().toString(), checkout(null)).id();
        assertEquals("ORDER_STATE_CONFLICT", assertThrows(DomainException.class, () -> pickups.issue(id, buyer)).code());
        orders.pay(id, buyer);
        orders.transition(id, merchantId, staff, new Transition(Action.ACCEPT, null, null));
        orders.transition(id, merchantId, staff, new Transition(Action.READY, null, null));
        return id;
    }

    private long employee(long merchant, String role) {
        return insert("""
                INSERT INTO employee (merchant_id, username, password_hash, display_name, role)
                VALUES (?, ?, 'test', '测试员工', ?)
                """, merchant, "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24), role);
    }

    private void stockFixture(int stock) {
        merchantId = insert("INSERT INTO merchant (name) VALUES (?)", "order-it-" + UUID.randomUUID());
        categoryId = insert("INSERT INTO category (merchant_id, name) VALUES (?, ?)", merchantId, "测试分类");
        stockEmployeeId = employee(merchantId, "ADMIN");
        productId = catalog.createProduct(merchantId, stockEmployeeId, new ProductInput(ProductType.DISH, categoryId,
                "并发测试饭", "", "", BigDecimal.TEN, stock, true, List.of(), null)).id();
    }

    private long buyerWithCart() {
        long buyer = insert("INSERT INTO `user` (username, password_hash, display_name) VALUES (?, ?, ?)",
                "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 25), "test", "测试用户");
        buyerIds.add(buyer);
        carts.put(buyer, new CartInput(merchantId, ItemType.DISH, productId, 1));
        return buyer;
    }

    private long coupon(long buyer) {
        activityId = insert("""
                INSERT INTO coupon_activity
                    (merchant_id, title, amount, min_amount, stock, total_stock, start_at, end_at, valid_until)
                VALUES (?, '测试券', 2.00, 8.00, 0, 1,
                        UTC_TIMESTAMP(6) - INTERVAL 1 HOUR, UTC_TIMESTAMP(6) + INTERVAL 1 HOUR,
                        UTC_TIMESTAMP(6) + INTERVAL 1 DAY)
                """, merchantId);
        return insert("""
                INSERT INTO user_coupon (activity_id, user_id, valid_until) VALUES (?, ?, UTC_TIMESTAMP(6) + INTERVAL 1 DAY)
                """, activityId, buyer);
    }

    private Checkout checkout(Long couponId) {
        return new Checkout(merchantId, couponId, "");
    }

    private void makeDue(long orderId) {
        jdbc.update("UPDATE orders SET expire_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = ?", orderId);
    }

    private String couponStatus(long id) {
        return jdbc.queryForObject("SELECT status FROM user_coupon WHERE id = ?", String.class, id);
    }

    private int stock() {
        return number("SELECT stock FROM dish WHERE id = ?", productId);
    }

    private int number(String sql, Object value) {
        return jdbc.queryForObject(sql, Integer.class, value);
    }

    private long insert(String sql, Object... values) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < values.length; index++) {
                statement.setObject(index + 1, values[index]);
            }
            return statement;
        }, key);
        return key.getKey().longValue();
    }

    private static <T> List<T> race(List<Callable<T>> jobs) throws Exception {
        var ready = new CountDownLatch(jobs.size());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(jobs.size())) {
            List<Future<T>> futures = jobs.stream().map(job -> pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("并发测试没有启动");
                }
                return job.call();
            })).toList();
            try {
                assertTrue(ready.await(10, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            List<T> results = new ArrayList<>(jobs.size());
            for (var future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    @AfterEach
    void cleanup() {
        reset(outboxMock());
        if (merchantId == null) {
            return;
        }
        jdbc.update("DELETE FROM inventory_movement WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM message_outbox WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM review WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE p FROM payment_record p JOIN orders o ON o.id = p.order_id WHERE o.merchant_id = ?", merchantId);
        jdbc.update("DELETE d FROM order_detail d JOIN orders o ON o.id = d.order_id WHERE o.merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM orders WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM shopping_cart WHERE merchant_id = ?", merchantId);
        if (activityId != null) {
            jdbc.update("DELETE FROM user_coupon WHERE activity_id = ?", activityId);
            jdbc.update("DELETE FROM coupon_activity WHERE id = ?", activityId);
        }
        jdbc.update("DELETE FROM setmeal_dish WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM setmeal WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM dish WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM category WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM employee WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM merchant WHERE id = ?", merchantId);
        if (otherMerchantId != null) {
            jdbc.update("DELETE FROM employee WHERE merchant_id = ?", otherMerchantId);
            jdbc.update("DELETE FROM merchant WHERE id = ?", otherMerchantId);
        }
        for (Long buyer : buyerIds) {
            jdbc.update("DELETE FROM `user` WHERE id = ?", buyer);
        }
    }

    private OutboxService outboxMock() {
        return AopTestUtils.getUltimateTargetObject(outbox);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    @MapperScan(basePackageClasses = {OrderMapper.class, CatalogMapper.class, OutboxMapper.class}, annotationClass = Mapper.class)
    static class Config {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            Flyway.configure().dataSource(dataSource).load().migrate();
            var configuration = new org.apache.ibatis.session.Configuration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setArgNameBasedConstructorAutoMapping(true);
            var bean = new SqlSessionFactoryBean();
            bean.setDataSource(dataSource);
            bean.setConfiguration(configuration);
            return bean.getObject();
        }

        @Bean
        JdbcTemplate jdbc(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        CartService cart(CartMapper cart, InventoryMapper inventory) {
            return new CartService(cart, inventory);
        }

        @Bean
        OutboxService outbox(OutboxMapper mapper) {
            return spy(new OutboxService(mapper, new ObjectMapper().findAndRegisterModules(), Clock.systemUTC()));
        }

        @Bean
        CatalogService catalog(CatalogMapper mapper, ReviewService reviews, InventoryMapper inventory) {
            return new CatalogService(mapper, mock(CatalogCache.class), mock(CatalogInvalidator.class), reviews, inventory);
        }

        @Bean
        OrderService orders(OrderMapper orders, CartMapper cart, CartService carts, InventoryMapper inventory,
                            OutboxService outbox, PickupService pickups) {
            return new OrderService(orders, cart, carts, inventory, outbox, pickups, 900);
        }

        @Bean
        PickupService pickups(OrderMapper orders, OutboxService outbox) {
            return new PickupService(orders, outbox, 120);
        }

        @Bean
        ReviewService reviewService(ReviewMapper reviews, OrderMapper orders) {
            return new ReviewService(reviews, orders, mock(CatalogInvalidator.class));
        }

        @Bean
        MerchantStatsService merchantStatsService(OrderMapper orders) {
            return new MerchantStatsService(orders);
        }
    }
}

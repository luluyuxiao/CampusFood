package com.campusfood.order;

import com.campusfood.catalog.CatalogInvalidator;
import com.campusfood.common.DomainException;
import com.campusfood.messaging.EventType;
import com.campusfood.messaging.OutboxService;
import com.campusfood.order.OrderModels.Action;
import com.campusfood.order.OrderModels.CartInput;
import com.campusfood.order.OrderModels.Checkout;
import com.campusfood.order.OrderModels.ItemType;
import com.campusfood.order.OrderModels.ReviewInput;
import com.campusfood.order.OrderModels.Status;
import com.campusfood.order.OrderModels.Transition;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;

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
    @Autowired OrderService orders;
    @Autowired OrderMapper orderMapper;
    @Autowired OutboxService outbox;
    @Autowired ReviewService reviews;
    @Autowired MerchantStatsService stats;

    private final List<Long> buyerIds = new ArrayList<>();
    private Long merchantId;
    private long productId;
    private Long activityId;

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

        Callable<Status> pay = () -> orders.pay(id, buyer).status();
        assertEquals(List.of(Status.PAID, Status.PAID), race(List.of(pay, pay)));
        makeDue(id);
        assertFalse(orders.expire(id));
        assertEquals(1, stock());
        assertEquals(1, number("SELECT COUNT(*) FROM payment_record WHERE order_id = ?", id));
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
        // 不发送 RabbitMQ 消息，直接运行生产用扫描任务。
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
        orders.transition(id, merchantId, new Transition(Action.ACCEPT, null));
        orders.transition(id, merchantId, new Transition(Action.READY, null));
        orders.transition(id, merchantId, new Transition(Action.COMPLETE, null));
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
        orders.transition(rejected, merchantId, new Transition(Action.REJECT, "售罄"));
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

    private void stockFixture(int stock) {
        merchantId = insert("INSERT INTO merchant (name) VALUES (?)", "order-it-" + UUID.randomUUID());
        long category = insert("INSERT INTO category (merchant_id, name) VALUES (?, ?)", merchantId, "测试分类");
        productId = insert("""
                INSERT INTO dish (merchant_id, category_id, name, price, stock) VALUES (?, ?, '并发测试饭', 10.00, ?)
                """, merchantId, category, stock);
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
        jdbc.update("DELETE FROM review WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE p FROM payment_record p JOIN orders o ON o.id = p.order_id WHERE o.merchant_id = ?", merchantId);
        jdbc.update("DELETE d FROM order_detail d JOIN orders o ON o.id = d.order_id WHERE o.merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM orders WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM shopping_cart WHERE merchant_id = ?", merchantId);
        if (activityId != null) {
            jdbc.update("DELETE FROM user_coupon WHERE activity_id = ?", activityId);
            jdbc.update("DELETE FROM coupon_activity WHERE id = ?", activityId);
        }
        jdbc.update("DELETE FROM dish WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM category WHERE merchant_id = ?", merchantId);
        jdbc.update("DELETE FROM merchant WHERE id = ?", merchantId);
        for (Long buyer : buyerIds) {
            jdbc.update("DELETE FROM `user` WHERE id = ?", buyer);
        }
    }

    private OutboxService outboxMock() {
        return AopTestUtils.getUltimateTargetObject(outbox);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    @MapperScan(basePackageClasses = OrderMapper.class, annotationClass = Mapper.class)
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
        OutboxService outbox() {
            return mock(OutboxService.class);
        }

        @Bean
        OrderService orders(OrderMapper orders, CartMapper cart, CartService carts, InventoryMapper inventory,
                            OutboxService outbox) {
            return new OrderService(orders, cart, carts, inventory, outbox, 900);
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

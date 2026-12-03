package com.campusfood.coupon;

import com.campusfood.messaging.EventType;
import com.campusfood.messaging.Events;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.session.Configuration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class CouponClaimsMysqlIT {
    private static final Instant NOW = Instant.parse("2026-10-01T10:00:00Z");

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static CouponClaimTransactions coupons;

    @BeforeAll
    static void prepare() throws Exception {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setArgNameBasedConstructorAutoMapping(true);
        configuration.addMapper(CouponMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setConfiguration(configuration);
        factory.setDataSource(source);
        var sessions = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        coupons = new CouponClaimTransactions(sessions.getMapper(CouponMapper.class), Clock.fixed(NOW, ZoneOffset.UTC),
                new SimpleMeterRegistry());
        jdbc.update("INSERT INTO merchant (id, name) VALUES (1, '测试餐厅')");
        for (int id = 1; id <= 30; id++) {
            jdbc.update("INSERT INTO `user` (id, username, password_hash, display_name) VALUES (?, ?, ?, ?)",
                    id, "coupontest" + id, "placeholder-for-test", "测试同学");
        }
    }

    @Test
    void concurrentConsumersRespectFinalDatabaseInventoryAndOneCouponPerUser() throws Exception {
        createActivity(21, 5);
        Events original = event(21, 1);
        assertThat(commit(original)).isEqualTo(ClaimStatus.SUCCEEDED);
        List<Callable<ClaimStatus>> attempts = new ArrayList<>();
        attempts.add(() -> commit(original));
        attempts.add(() -> commit(event(21, 1)));
        for (long id = 2; id <= 30; id++) {
            Events claim = event(21, id);
            attempts.add(() -> commit(claim));
        }
        try (var workers = Executors.newFixedThreadPool(12)) {
            int successfulDeliveries = 0;
            for (var future : workers.invokeAll(attempts)) {
                if (future.get() == ClaimStatus.SUCCEEDED) {
                    successfulDeliveries++;
                }
            }
            assertThat(successfulDeliveries).isEqualTo(5);
        }
        assertThat(stock(21)).isZero();
        assertThat(number("SELECT COUNT(*) FROM user_coupon WHERE activity_id = 21")).isEqualTo(5);
        assertThat(number("SELECT COUNT(*) FROM user_coupon WHERE activity_id = 21 AND user_id = 1")).isEqualTo(1);
        assertThat(number("SELECT COUNT(*) FROM coupon_claim_request WHERE activity_id = 21 AND status = 'SUCCEEDED'"))
                .isEqualTo(5);
    }

    @Test
    void rollbackAfterWritingCouponDoesNotPersistResultOrDecrementAndSameDeliveryCanSucceed() {
        createActivity(22, 1);
        Events event = event(22, 2);

        assertThatThrownBy(() -> tx.executeWithoutResult(transaction -> {
            coupons.complete(event);
            throw new IllegalStateException("在提交前注入故障");
        })).hasMessageContaining("提交前注入故障");
        assertThat(stock(22)).isEqualTo(1);
        assertThat(number("SELECT COUNT(*) FROM user_coupon WHERE activity_id = 22")).isZero();
        assertThat(number("SELECT COUNT(*) FROM coupon_claim_request WHERE activity_id = 22")).isZero();

        assertThat(commit(event)).isEqualTo(ClaimStatus.SUCCEEDED);
        Events repeated = new Events(event.id(), event.type(), event.businessId(), event.merchantId(), event.userId(),
                null, event.executeAt().plusNanos(8_123_451));
        assertThat(commit(repeated)).isEqualTo(ClaimStatus.SUCCEEDED);
        assertThat(stock(22)).isZero();
        assertThat(number("SELECT COUNT(*) FROM user_coupon WHERE activity_id = 22")).isEqualTo(1);
    }

    private void createActivity(long activityId, int stock) {
        var at = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO coupon_activity (id, merchant_id, title, amount, min_amount, stock, total_stock,
                    start_at, end_at, valid_until)
                VALUES (?, 1, '测试活动', 1, 0, ?, ?, ?, ?, ?)
                """, activityId, stock, stock, at.minusSeconds(1), at.plusMinutes(5), at.plusDays(1));
    }

    private Events event(long activityId, long userId) {
        return new Events(UUID.randomUUID().toString(), EventType.COUPON_CLAIM, activityId, 1, userId, null, NOW);
    }

    private ClaimStatus commit(Events event) {
        return tx.execute(transaction -> coupons.complete(event));
    }

    private int number(String sql) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Integer.class));
    }

    private int stock(long activityId) {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT stock FROM coupon_activity WHERE id = ?", Integer.class,
                activityId));
    }
}

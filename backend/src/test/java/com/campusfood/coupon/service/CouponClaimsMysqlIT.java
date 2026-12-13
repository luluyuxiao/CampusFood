package com.campusfood.coupon.service;

import com.campusfood.common.DomainException;
import com.campusfood.coupon.mapper.CouponMapper;
import com.campusfood.coupon.model.CouponViews;
import com.campusfood.coupon.model.UserCouponStatus;
import org.apache.ibatis.session.Configuration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
class CouponClaimsMysqlIT {
    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate redis;
    private static CouponSoldOutMarker marker;
    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager manager;
    private static CouponMapper mapper;
    private static CouponService coupons;

    @BeforeAll
    static void prepare() throws Exception {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setArgNameBasedConstructorAutoMapping(true);
        configuration.addMapper(CouponMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setConfiguration(configuration);
        factory.setDataSource(source);
        var sessions = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        mapper = sessions.getMapper(CouponMapper.class);
        connection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        marker = new CouponSoldOutMarker(redis, true, 30);
        coupons = service(mapper, marker);
        jdbc.update("INSERT INTO merchant (id, name) VALUES (1, '测试餐厅')");
        for (int id = 1; id <= 30; id++) {
            jdbc.update("INSERT INTO `user` (id, username, password_hash, display_name) VALUES (?, ?, ?, ?)",
                    id, "coupontest" + id, "placeholder-for-test", "测试同学");
        }
    }

    @AfterAll
    static void close() {
        if (connection != null) connection.destroy();
    }

    private static CouponService service(CouponMapper dao, CouponSoldOutMarker hint) {
        return new CouponService(dao, mock(CouponRateLimiter.class), hint, manager);
    }

    @Test
    void thirtyBuyersReceiveFiveCoupons() throws Exception {
        createActivity(21, 5);
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (long id = 1; id <= 30; id++) {
            long user = id;
            calls.add(() -> {
                try {
                    coupons.claim(21, user);
                    return true;
                } catch (DomainException ex) {
                    assertThat(ex.code()).isEqualTo("COUPON_SOLD_OUT");
                    return false;
                }
            });
        }
        try (var workers = Executors.newFixedThreadPool(12)) {
            int successes = 0;
            for (var future : workers.invokeAll(calls)) {
                if (future.get()) successes++;
            }
            assertThat(successes).isEqualTo(5);
        }
        assertThat(stock(21)).isZero();
        assertThat(issued(21)).isEqualTo(5);
        assertThat(marker.isMarked(21)).isTrue();
        assertConserved(21);
    }

    @Test
    void duplicateInsertRollsBackExtraDecrementAndReturnsWinner() throws Exception {
        raceSameUser(22, 2);
    }

    @Test
    void lastCouponRacingWithSameUserAndLaterResponseLossRetryReturnsWinner() throws Exception {
        raceSameUser(23, 1);
    }

    private void raceSameUser(long activity, int inventory) throws Exception {
        createActivity(activity, inventory);
        // 两个真实事务都读到空后才允许执行条件扣减。库存为 2 时必然撞唯一键。
        var gate = new CyclicBarrier(2);
        CouponMapper synchronizedRead = mock(CouponMapper.class, delegatesTo(mapper));
        doAnswer(call -> {
            var found = mapper.ownedCoupon(call.getArgument(0), call.getArgument(1));
            if (found == null) gate.await(10, TimeUnit.SECONDS);
            return found;
        }).when(synchronizedRead).ownedCoupon(anyLong(), anyLong());
        var service = service(synchronizedRead, marker);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Callable<CouponViews.Mine> claim = () -> service.claim(activity, 1);
            var replies = workers.invokeAll(List.of(claim, claim));
            long couponId = replies.getFirst().get().id();
            assertThat(replies.getLast().get().id()).isEqualTo(couponId);
            assertThat(coupons.claim(activity, 1).id()).isEqualTo(couponId);
        }
        assertThat(stock(activity)).isEqualTo(inventory - 1);
        assertThat(issued(activity)).isEqualTo(1);
        assertThat(marker.isMarked(activity)).isEqualTo(inventory == 1);
        assertConserved(activity);
    }

    @Test
    void failedInsertRollsBackDeductionAndCanRetry() {
        createActivity(24, 1);
        CouponMapper failing = mock(CouponMapper.class, delegatesTo(mapper));
        doAnswer(call -> {
            mapper.issue(call.getArgument(0), call.getArgument(1));
            throw new IllegalStateException("injected coupon failure after insert");
        }).when(failing).issue(anyLong(), anyLong());
        var interrupted = service(failing, marker);
        assertThatThrownBy(() -> interrupted.claim(24, 2)).hasMessageContaining("injected coupon failure");
        assertThat(stock(24)).isEqualTo(1);
        assertThat(issued(24)).isZero();
        assertThat(marker.isMarked(24)).isFalse();
        assertThat(coupons.claim(24, 2).id()).isPositive();
    }

    @Test
    void activityWindowAndUserEligibilityGuardTheWrite() {
        createActivity(25, 1);
        jdbc.update("UPDATE coupon_activity SET start_at = UTC_TIMESTAMP(6) + INTERVAL 1 HOUR WHERE id = 25");
        assertThatThrownBy(() -> coupons.claim(25, 1)).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("COUPON_NOT_STARTED"));
        jdbc.update("UPDATE coupon_activity SET start_at = UTC_TIMESTAMP(6) - INTERVAL 2 DAY, "
                + "end_at = UTC_TIMESTAMP(6) - INTERVAL 1 DAY WHERE id = 25");
        assertThatThrownBy(() -> coupons.claim(25, 1)).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("COUPON_ENDED"));
        createActivity(26, 1);
        assertThatThrownBy(() -> coupons.claim(26, 99)).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("FORBIDDEN"));
        assertThat(stock(25)).isEqualTo(1);
        assertThat(stock(26)).isEqualTo(1);
        assertThat(marker.isMarked(25)).isFalse();
        assertThat(marker.isMarked(26)).isFalse();
    }

    @Test
    void onlyOutermostCommitPublishesTheMarker() {
        createActivity(27, 1);
        var outer = new TransactionTemplate(manager);
        outer.executeWithoutResult(status -> {
            coupons.claim(27, 1);
            assertThat(stock(27)).isZero();
            assertThat(marker.isMarked(27)).isFalse();
            status.setRollbackOnly();
        });
        assertThat(marker.isMarked(27)).isFalse();
        assertThat(stock(27)).isOne();
        assertThat(issued(27)).isZero();
        outer.executeWithoutResult(status -> {
            coupons.claim(27, 1);
            assertThat(marker.isMarked(27)).isFalse();
        });
        assertThat(redis.opsForValue().get("cf:coupon:soldout:27")).isEqualTo("1");
        assertThat(redis.getExpire("cf:coupon:soldout:27")).isBetween(1L, 30L);
        assertConserved(27);
    }

    @Test
    void markedRequestsReadCurrentCouponAndEligibilityWithoutUpdatingStock() {
        createActivity(28, 1);
        long original = coupons.claim(28, 1).id();
        CouponMapper observed = mock(CouponMapper.class, delegatesTo(mapper));
        var fast = service(observed, marker);
        assertThat(fast.claim(28, 1).id()).isEqualTo(original);
        assertThatThrownBy(() -> fast.claim(28, 2)).isInstanceOfSatisfying(DomainException.class, error -> {
            assertThat(error.status().value()).isEqualTo(409);
            assertThat(error.code()).isEqualTo("COUPON_SOLD_OUT");
        });
        jdbc.update("UPDATE user_coupon SET status = 'USED' WHERE id = ?", original);
        jdbc.update("UPDATE coupon_activity SET end_at = UTC_TIMESTAMP(6) WHERE id = 28");
        assertThat(fast.claim(28, 1).status()).isEqualTo(UserCouponStatus.USED);
        assertThatThrownBy(() -> fast.claim(28, 2)).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("COUPON_ENDED"));
        verify(observed, never()).takeStock(anyLong(), anyLong());
        verify(observed, never()).issue(anyLong(), anyLong());
        assertConserved(28);
    }

    @Test
    void markerExpiryFallsBackAndOnlyConfirmedSelloutRepopulatesIt() {
        createActivity(29, 1);
        coupons.claim(29, 1);
        assertThat(redis.expire("cf:coupon:soldout:29", Duration.ofMillis(120))).isTrue();
        await().atMost(Duration.ofSeconds(3)).until(() -> !marker.isMarked(29));
        assertThatThrownBy(() -> coupons.claim(29, 99)).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("FORBIDDEN"));
        assertThat(marker.isMarked(29)).isFalse();
        CouponMapper observed = mock(CouponMapper.class, delegatesTo(mapper));
        assertThatThrownBy(() -> service(observed, marker).claim(29, 2)).isInstanceOfSatisfying(DomainException.class,
                error -> assertThat(error.code()).isEqualTo("COUPON_SOLD_OUT"));
        verify(observed).takeStock(29, 2);
        assertThat(marker.isMarked(29)).isTrue();
        assertConserved(29);
    }

    @Test
    void adjustmentEvictsAfterCommitAndLateMarkerCannotRejectAvailableStock() {
        createActivity(30, 1);
        jdbc.update("UPDATE coupon_activity SET start_at = UTC_TIMESTAMP(6) + INTERVAL 1 HOUR WHERE id = 30");
        marker.mark(30);
        var admin = new CouponManagement(mapper, Clock.systemUTC(), marker);
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            admin.adjust(1, 30, 1);
            status.setRollbackOnly();
        });
        assertThat(stock(30)).isOne();
        assertThat(marker.isMarked(30)).isTrue();
        tx.executeWithoutResult(status -> {
            admin.adjust(1, 30, 1);
            assertThat(marker.isMarked(30)).isTrue();
        });
        assertThat(marker.isMarked(30)).isFalse();
        jdbc.update("UPDATE coupon_activity SET start_at = UTC_TIMESTAMP(6) - INTERVAL 1 HOUR WHERE id = 30");
        marker.mark(30);
        assertThat(coupons.claim(30, 1).id()).isPositive();
        assertThat(marker.isMarked(30)).isFalse();
        assertThat(stock(30)).isOne();
        assertConserved(30);
    }

    @Test
    void redisReadAndWriteFailureCannotTurnCommittedCouponIntoAnError() {
        createActivity(31, 1);
        var broken = mock(StringRedisTemplate.class);
        when(broken.opsForValue()).thenThrow(new RedisConnectionFailureException("injected marker failure"));
        var faulty = service(mapper, new CouponSoldOutMarker(broken, true, 30));
        var reply = faulty.claim(31, 1);
        assertThat(stock(31)).isZero();
        assertThat(marker.isMarked(31)).isFalse();
        assertThat(coupons.claim(31, 1).id()).isEqualTo(reply.id());
        assertConserved(31);
    }

    private static void assertConserved(long id) {
        int total = jdbc.queryForObject("SELECT total_stock FROM coupon_activity WHERE id = ?", Integer.class, id);
        int owners = jdbc.queryForObject("SELECT COUNT(DISTINCT user_id) FROM user_coupon WHERE activity_id = ?",
                Integer.class, id);
        assertThat(stock(id)).isNotNegative();
        assertThat(issued(id)).isEqualTo(owners);
        assertThat(stock(id) + owners).isEqualTo(total);
    }

    private static void createActivity(long id, int stock) {
        jdbc.update("""
                INSERT INTO coupon_activity (id, merchant_id, title, amount, min_amount, stock, total_stock,
                    start_at, end_at, valid_until)
                VALUES (?, 1, '测试活动', 1, 0, ?, ?, UTC_TIMESTAMP(6) - INTERVAL 1 DAY,
                        UTC_TIMESTAMP(6) + INTERVAL 1 DAY, UTC_TIMESTAMP(6) + INTERVAL 2 DAY)
                """, id, stock, stock);
    }

    private static int stock(long id) {
        return jdbc.queryForObject("SELECT stock FROM coupon_activity WHERE id = ?", Integer.class, id);
    }

    private static int issued(long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_coupon WHERE activity_id = ?", Integer.class, id);
    }
}

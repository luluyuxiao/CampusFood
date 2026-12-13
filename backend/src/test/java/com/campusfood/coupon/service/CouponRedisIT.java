package com.campusfood.coupon.service;

import com.campusfood.common.DomainException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers(disabledWithoutDocker = true)
class CouponRedisIT {
    @Container
    private static final GenericContainer<?> CONTAINER = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        connection = newConnection();
        redis = new StringRedisTemplate(connection);
    }

    private static LettuceConnectionFactory newConnection() {
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(CONTAINER.getHost(),
                CONTAINER.getMappedPort(6379)));
        factory.afterPropertiesSet();
        return factory;
    }

    @AfterAll
    static void close() {
        if (connection != null) connection.destroy();
    }

    @Test
    void concurrentBurstSharesAnAtomicBucketPerActivityAndUser() throws Exception {
        var limiter = new CouponRateLimiter(redis, 10_000, 5, true, 1000, 200);
        Callable<Boolean> request = () -> {
            try {
                limiter.check(1, 1);
                return true;
            } catch (DomainException limited) {
                assertThat(limited.code()).isEqualTo("COUPON_RATE_LIMITED");
                assertThat(limited.status().value()).isEqualTo(429);
                return false;
            }
        };
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            int allowed = 0;
            for (var result : workers.invokeAll(Collections.nCopies(20, request))) {
                if (result.get()) allowed++;
            }
            assertThat(allowed).isEqualTo(5);
        }
        limiter.check(1, 2);
        limiter.check(2, 1);
    }

    @Test
    void sixthRequestIsRejectedUntilTheTenSecondWindowExpires() {
        var limiter = new CouponRateLimiter(redis, 10_000, 5, true, 1000, 200);
        for (int i = 0; i < 5; i++) limiter.check(3, 1);
        var rejected = assertThrows(DomainException.class, () -> limiter.check(3, 1));
        assertThat(rejected.status().value()).isEqualTo(429);
        assertThat(rejected.code()).isEqualTo("COUPON_RATE_LIMITED");
        assertThat(rejected.getMessage()).isEqualTo("领取过于频繁，请稍后重试。");
        limiter.check(3, 2);
        String key = "cf:coupon:rate:3:1";
        assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isBetween(1L, 10_000L);
        await().atMost(Duration.ofSeconds(12)).until(() -> !redis.hasKey(key));
        limiter.check(3, 1);
        assertThat(redis.opsForZSet().size(key)).isEqualTo(1L);
    }

    @Test
    void twoClientsShareTheSameActivityQuotaAcrossConcurrentUsers() throws Exception {
        var otherConnection = newConnection();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = new CouponRateLimiter(redis, 10_000, 5, true, 5000, 7);
            var second = new CouponRateLimiter(new StringRedisTemplate(otherConnection), 10_000, 5, true, 5000, 7);
            var calls = new ArrayList<Callable<Boolean>>();
            for (long id = 1; id <= 40; id++) {
                long user = id;
                var instance = user % 2 == 0 ? first : second;
                calls.add(() -> {
                    try {
                        instance.check(4, user);
                        return true;
                    } catch (DomainException rejected) {
                        assertThat(rejected.status().value()).isEqualTo(429);
                        assertThat(rejected.code()).isEqualTo("COUPON_ACTIVITY_RATE_LIMITED");
                        assertThat(rejected.getMessage()).isEqualTo("当前活动参与人数较多，请稍后重试。");
                        return false;
                    }
                });
            }
            int accepted = 0;
            for (var result : workers.invokeAll(calls)) {
                if (result.get()) accepted++;
            }
            assertThat(accepted).isEqualTo(7);
            assertThat(redis.opsForZSet().size("cf:coupon:activity:rate:4")).isEqualTo(7L);
            assertThat(redis.getExpire("cf:coupon:activity:rate:4", TimeUnit.MILLISECONDS)).isBetween(1L, 5000L);
            second.check(5, 1);
        } finally {
            otherConnection.destroy();
        }
    }

    @Test
    void acceptedScoresNeverExceedTheLimitInAnySlidingWindow() throws Exception {
        int windowMs = 500;
        int limit = 3;
        var limiter = new CouponRateLimiter(redis, 10_000, 5, true, windowMs, limit);
        // 从 Redis 实际写入的时间戳重建放行序列，检查跨窗口的每一组连续放行。
        var scores = new ArrayList<Long>();
        for (int user = 1; user <= 18; user++) {
            try {
                limiter.check(6, user);
                var latest = redis.opsForZSet().rangeWithScores("cf:coupon:activity:rate:6", -1, -1);
                scores.add(latest.iterator().next().getScore().longValue());
            } catch (DomainException rejected) {
                assertThat(rejected.code()).isEqualTo("COUPON_ACTIVITY_RATE_LIMITED");
            }
            Thread.sleep(100);
        }
        assertThat(scores.size()).isGreaterThan(2 * limit);
        for (int i = limit; i < scores.size(); i++) {
            assertThat(scores.get(i) - scores.get(i - limit)).isGreaterThanOrEqualTo(windowMs);
        }
    }

    @Test
    void onlyRequestsPassingTheUserCheckConsumeActivityCapacity() {
        var limiter = new CouponRateLimiter(redis, 10_000, 1, true, 5000, 2);
        limiter.check(7, 1);
        assertThat(assertThrows(DomainException.class, () -> limiter.check(7, 1)).code())
                .isEqualTo("COUPON_RATE_LIMITED");
        limiter.check(7, 2);
        assertThat(assertThrows(DomainException.class, () -> limiter.check(7, 3)).code())
                .isEqualTo("COUPON_ACTIVITY_RATE_LIMITED");
        assertThat(assertThrows(DomainException.class, () -> limiter.check(7, 3)).code())
                .isEqualTo("COUPON_RATE_LIMITED");
        assertThat(redis.opsForZSet().size("cf:coupon:activity:rate:7")).isEqualTo(2L);
    }

    @Test
    void disablingTheActivityWindowStillEnforcesTheUserWindow() {
        var limiter = new CouponRateLimiter(redis, 10_000, 1, false, 1000, 1);
        limiter.check(8, 1);
        limiter.check(8, 2);
        assertThat(redis.hasKey("cf:coupon:activity:rate:8")).isFalse();
        assertThat(assertThrows(DomainException.class, () -> limiter.check(8, 1)).code())
                .isEqualTo("COUPON_RATE_LIMITED");
    }

    @Test
    void failureInEitherRedisScriptReturnsServiceUnavailable() {
        var limiter = new CouponRateLimiter(redis, 10_000, 5, true, 1000, 200);
        // 在独立 Redis 中用错误的键类型触发真实脚本错误。
        for (String key : new String[]{"cf:coupon:rate:9:1", "cf:coupon:activity:rate:9"}) {
            redis.opsForValue().set(key, "wrong-type");
            var failure = assertThrows(DomainException.class, () -> limiter.check(9, 1));
            assertThat(failure.status().value()).isEqualTo(503);
            assertThat(failure.code()).isEqualTo("COUPON_TEMPORARILY_UNAVAILABLE");
            redis.delete(key);
        }
    }
}

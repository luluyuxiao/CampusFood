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

import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class CouponRedisIT {
    @Container
    private static final GenericContainer<?> CONTAINER = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        connection = new LettuceConnectionFactory(new RedisStandaloneConfiguration(CONTAINER.getHost(),
                CONTAINER.getMappedPort(6379)));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
    }

    @AfterAll
    static void close() {
        if (connection != null) connection.destroy();
    }

    @Test
    void concurrentBurstSharesAnAtomicBucketPerActivityAndUser() throws Exception {
        var limiter = new CouponRateLimiter(redis, 10_000, 5);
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
    void oldHitsExpireAndARequestCanSucceedAgain() throws Exception {
        var limiter = new CouponRateLimiter(redis, 200, 1);
        limiter.check(3, 1);
        assertThatThrownBy(() -> limiter.check(3, 1)).isInstanceOf(DomainException.class);
        Thread.sleep(250);
        limiter.check(3, 1);
    }
}

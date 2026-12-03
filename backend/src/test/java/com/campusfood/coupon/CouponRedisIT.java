package com.campusfood.coupon;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static com.campusfood.coupon.CouponRedis.script;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class CouponRedisIT {
    @Container
    private static final GenericContainer<?> CONTAINER = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate redis;
    private static CouponRedis coupons;

    @BeforeAll
    static void connect() {
        connection = new LettuceConnectionFactory(new RedisStandaloneConfiguration(CONTAINER.getHost(),
                CONTAINER.getMappedPort(6379)));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        coupons = new CouponRedis(redis);
    }

    @AfterAll
    static void close() {
        if (connection != null) {
            connection.destroy();
        }
    }

    @Test
    void concurrentReservationHasBoundedStockAndStableRequestThenCanReclaimAndCompensate() throws Exception {
        long activity = 11;
        String requestId = UUID.randomUUID().toString();
        var definition = activity(activity, 4);
        assertThat(coupons.prepare(definition)).isEqualTo(1);
        assertThat(coupons.claim(activity, 1, requestId)).isEqualTo("NOT_READY");
        assertThat(coupons.open(definition)).isTrue();

        List<Callable<String>> duplicates = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            duplicates.add(() -> coupons.claim(activity, 1, UUID.randomUUID().toString()));
        }
        String winner;
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            List<String> replies = new ArrayList<>();
            for (var result : clients.invokeAll(duplicates)) {
                replies.add(result.get());
            }
            assertThat(replies.stream().filter(value -> value.startsWith("PENDING|")).count()).isEqualTo(1);
            List<String> ids = replies.stream().map(value -> value.substring(value.indexOf('|') + 1)).distinct().toList();
            assertThat(ids).hasSize(1);
            winner = ids.getFirst();

            List<Callable<String>> attempts = new ArrayList<>();
            for (long user = 2; user < 82; user++) {
                long userId = user;
                attempts.add(() -> coupons.claim(activity, userId, UUID.randomUUID().toString()));
            }
            long accepted = 0;
            for (var future : clients.invokeAll(attempts)) {
                if (future.get().startsWith("PENDING|")) {
                    accepted++;
                }
            }
            assertThat(accepted).isEqualTo(3);
        }
        assertThat(stock(activity)).isEqualTo("0");
        assertThat(redis.opsForStream().size(CouponKeys.STREAM)).isEqualTo(4);

        var group = script("coupon_stream_group", Long.class);
        redis.execute(group, List.of(CouponKeys.STREAM), CouponKeys.GROUP);
        var first = redis.opsForStream().read(org.springframework.data.redis.connection.stream.Consumer.from(
                        CouponKeys.GROUP, "crashed"), org.springframework.data.redis.connection.stream.StreamReadOptions.empty().count(1),
                org.springframework.data.redis.connection.stream.StreamOffset.create(CouponKeys.STREAM,
                        org.springframework.data.redis.connection.stream.ReadOffset.lastConsumed()));
        assertThat(first).hasSize(1);
        List<?> reclaimed = redis.execute(script("coupon_stream_reclaim", List.class), List.of(CouponKeys.STREAM),
                CouponKeys.GROUP, "healthy", "0", "0-0", "8");
        assertThat(reclaimed).hasSize(7);
        String streamId = (String) reclaimed.get(1);
        var ack = script("coupon_stream_ack", Long.class);
        assertThat(redis.execute(ack, List.of(CouponKeys.STREAM), CouponKeys.GROUP, streamId)).isEqualTo(1);
        assertThat(redis.execute(ack, List.of(CouponKeys.STREAM), CouponKeys.GROUP, streamId)).isEqualTo(0);

        var receipt = new CouponMapper.Receipt(winner, activity, 1, ClaimStatus.FAILED, "测试", definition.startAt());
        coupons.finish(new CouponMapper.Receipt(requestId, activity, 1, ClaimStatus.FAILED, "测试", definition.startAt()));
        assertThat(stock(activity)).isEqualTo("0");
        coupons.finish(receipt);
        coupons.finish(receipt);
        assertThat(stock(activity)).isEqualTo("1");
    }

    @Test
    void incorrectlyTypedRequestKeyFailsBeforeInventoryIsTouched() {
        long activity = 12;
        var definition = activity(activity, 1);
        coupons.prepare(definition);
        coupons.open(definition);
        String requestId = UUID.randomUUID().toString();
        redis.opsForHash().put(CouponKeys.request(requestId), "wrong", "type");

        assertThatThrownBy(() -> coupons.claim(activity, 2, requestId)).hasStackTraceContaining("INVALID_COUPON_CLAIM");
        assertThat(stock(activity)).isEqualTo("1");
    }

    private CouponMapper.Activity activity(long id, int stock) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return new CouponMapper.Activity(id, 1, "测试券", stock, stock, BigDecimal.ONE, BigDecimal.ZERO,
                now.minusMinutes(1), now.plusMinutes(10), now.plusDays(1), 1, 0, false);
    }

    private Object stock(long activityId) {
        return redis.opsForHash().get(CouponKeys.activity(activityId), "stock");
    }
}

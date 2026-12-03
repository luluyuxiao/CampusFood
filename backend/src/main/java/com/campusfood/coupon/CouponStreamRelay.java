package com.campusfood.coupon;

import com.campusfood.messaging.ConfirmedPublisher;
import com.campusfood.messaging.EventType;
import com.campusfood.messaging.Events;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.campusfood.coupon.CouponRedis.script;

@Component
@ConditionalOnProperty(name = "campusfood.messaging.jobs-enabled", havingValue = "true", matchIfMissing = true)
class CouponStreamRelay {
    private static final Logger log = LoggerFactory.getLogger(CouponStreamRelay.class);
    private static final int BATCH_SIZE = 12;
    private static final DefaultRedisScript<Long> GROUP = script("coupon_stream_group", Long.class);
    private static final DefaultRedisScript<List> RECLAIM = script("coupon_stream_reclaim", List.class);
    private static final DefaultRedisScript<Long> ACK = script("coupon_stream_ack", Long.class);

    private final StringRedisTemplate redis;
    private final ConfirmedPublisher publisher;
    private final MeterRegistry metrics;
    private final String consumer = UUID.randomUUID().toString();
    private final String reclaimMs;
    private String cursor = "0-0";
    private int failures;
    private long resumeNanos;

    CouponStreamRelay(StringRedisTemplate redis, ConfirmedPublisher publisher, MeterRegistry metrics,
                      @Value("${campusfood.coupon.reclaim-ms:45000}") long reclaimMs) {
        this.redis = redis;
        this.publisher = publisher;
        this.metrics = metrics;
        this.reclaimMs = Long.toString(reclaimMs);
    }

    @Scheduled(fixedDelayString = "${campusfood.coupon.relay-delay-ms:500}")
    public void relay() {
        if (failures != 0 && System.nanoTime() - resumeNanos < 0) {
            return;
        }
        try {
            redis.execute(GROUP, List.of(CouponKeys.STREAM), CouponKeys.GROUP);
            recover();
            var options = StreamReadOptions.empty().count(BATCH_SIZE);
            var at = StreamOffset.create(CouponKeys.STREAM, ReadOffset.lastConsumed());
            var member = Consumer.from(CouponKeys.GROUP, consumer);
            List<MapRecord<String, String, String>> fresh = redis.<String, String>opsForStream().read(member, options, at);
            if (fresh != null) {
                for (var record : fresh) {
                    Map<String, String> fields = record.getValue();
                    publish(record.getId().getValue(), fields.get("request"), fields.get("user"),
                            fields.get("activity"), fields.get("merchant"), fields.get("accepted"));
                }
            }
            failures = 0;
        } catch (RuntimeException exception) {
            failures = Math.min(failures + 1, 6);
            resumeNanos = System.nanoTime() + (1L << failures) * 500_000_000;
            metrics.counter("campusfood.coupon.stream", "result", "retained").increment();
            log.warn("优惠券 Stream 投递待重试，未确认条目保留 error={}", exception.getMessage());
        }
    }

    private void recover() {
        List<?> entries = redis.execute(RECLAIM, List.of(CouponKeys.STREAM), CouponKeys.GROUP, consumer,
                reclaimMs, cursor, Integer.toString(BATCH_SIZE));
        if (entries == null || entries.isEmpty()) {
            return;
        }
        cursor = (String) entries.getFirst();
        for (int index = 1; index < entries.size(); index += 6) {
            publish((String) entries.get(index), (String) entries.get(index + 1), (String) entries.get(index + 2),
                    (String) entries.get(index + 3), (String) entries.get(index + 4), (String) entries.get(index + 5));
        }
    }

    private void publish(String streamId, String requestId, String userId, String activityId, String merchantId,
                         String acceptedAt) {
        var event = new Events(requestId, EventType.COUPON_CLAIM, Long.parseLong(activityId),
                Long.parseLong(merchantId), Long.parseLong(userId), null, Instant.ofEpochMilli(Long.parseLong(acceptedAt)));
        publisher.publish(event);
        // 只有确知已路由且 Confirm 后才从 PEL 删除。发布结果未知时由其他实例按租约重新认领。
        redis.execute(ACK, List.of(CouponKeys.STREAM), CouponKeys.GROUP, streamId);
        metrics.counter("campusfood.coupon.stream", "result", "confirmed").increment();
    }
}

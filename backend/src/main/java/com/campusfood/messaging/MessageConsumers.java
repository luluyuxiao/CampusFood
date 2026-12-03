package com.campusfood.messaging;

import com.campusfood.coupon.CouponClaimTransactions;
import com.campusfood.order.OrderService;
import com.campusfood.websocket.OrderSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "campusfood.messaging.listeners-enabled", havingValue = "true", matchIfMissing = true)
public class MessageConsumers {
    private static final Logger log = LoggerFactory.getLogger(MessageConsumers.class);
    private final ObjectMapper json;
    private final OrderService orders;
    private final CouponClaimTransactions coupons;
    private final OrderSocket sockets;
    private final ConfirmedPublisher publisher;
    private final OutboxService outbox;
    private final MeterRegistry meters;
    private final int maxRetries;

    MessageConsumers(ObjectMapper json, OrderService orders, CouponClaimTransactions coupons, OrderSocket sockets,
                     ConfirmedPublisher publisher, OutboxService outbox, MeterRegistry meters,
                     @Value("${campusfood.messaging.consumer-max-retries:4}") int maxRetries) {
        this.json = json;
        this.orders = orders;
        this.coupons = coupons;
        this.sockets = sockets;
        this.publisher = publisher;
        this.outbox = outbox;
        this.meters = meters;
        this.maxRetries = maxRetries;
    }

    @RabbitListener(queues = {RabbitRoutes.TIMEOUT_QUEUE, RabbitRoutes.NOTIFY_QUEUE, RabbitRoutes.CLAIM_QUEUE},
            ackMode = "MANUAL", concurrency = "${campusfood.messaging.consumer-concurrency:2-4}")
    public void handle(Message message, Channel channel) throws IOException {
        var properties = message.getMessageProperties();
        long delivery = properties.getDeliveryTag();
        Delivery parsed;
        try {
            parsed = read(message);
            if (!queue(parsed.event().type()).equals(properties.getConsumerQueue())) {
                throw new IllegalArgumentException("消息与队列不匹配");
            }
        } catch (IOException | IllegalArgumentException exception) {
            channel.basicReject(delivery, false);
            count("invalid");
            log.warn("消息格式无效或队列不匹配 queue={}, id={}", properties.getConsumerQueue(), properties.getMessageId());
            return;
        }
        Events event = parsed.event();
        try {
            switch (event.type()) {
                case ORDER_TIMEOUT -> orders.expire(event.businessId());
                case COUPON_CLAIM -> coupons.recordOutcome(coupons.complete(event));
                case NEW_ORDER, ORDER_UPDATED, ORDER_URGED -> sockets.notify(event.id(), event.type().name(),
                        event.businessId(), event.merchantId(), event.userId(), event.status());
            }
        } catch (RuntimeException exception) {
            retryOrDeadLetter(channel, delivery, parsed, exception);
            return;
        }
        // 事务 Service 经 Spring 代理返回后再 ACK。即使 ACK 丢失，重投也会读到已提交的状态。
        channel.basicAck(delivery, false);
        count("acked");
    }

    @RabbitListener(queues = RabbitRoutes.DEAD_QUEUE, ackMode = "MANUAL", concurrency = "1")
    public void archiveFailure(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        Delivery delivery;
        try {
            delivery = read(message);
        } catch (IOException | IllegalArgumentException exception) {
            // 无法验证租户的消息只进入运维隔离队列，不显示在任何商家的补偿页面。
            channel.basicReject(tag, false);
            count("quarantined");
            return;
        }
        try {
            outbox.recordDead(delivery.generation(), delivery.event(), delivery.attempt());
        } catch (RuntimeException exception) {
            // 记录提交结果不明确时原消息保留。独立监听器短暂退避，避免数据库故障时空转。
            backOff();
            channel.basicNack(tag, false, true);
            count("archive_retry");
            log.warn("死信还未归档 id={}, error={}", delivery.event().id(), exception.getMessage());
            return;
        }
        channel.basicAck(tag, false);
        count("archived");
    }

    private void retryOrDeadLetter(Channel channel, long delivery, Delivery failed, RuntimeException cause)
            throws IOException {
        Events event = failed.event();
        int attempt = failed.attempt();
        if (attempt >= maxRetries) {
            channel.basicReject(delivery, false);
            count("dead");
            log.error("消费次数已达上限，消息进入死信队列 id={}, type={}", event.id(), event.type(), cause);
            return;
        }
        try {
            publisher.retry(event, failed.generation(), attempt + 1);
        } catch (RuntimeException exception) {
            // 重试副本若未确认，原消息保留。Rabbit quorum 的 delivery-limit 为持续重投提供最终死信出口。
            channel.basicNack(delivery, false, true);
            count("requeued");
            log.warn("无法确认重试副本，保留原消息 id={}, error={}", event.id(), exception.getMessage());
            return;
        }
        channel.basicAck(delivery, false);
        count("retry");
        log.warn("消费待重试 id={}, type={}, attempt={}, error={}", event.id(), event.type(), attempt + 1, cause.getMessage());
    }

    private Delivery read(Message message) throws IOException {
        Events event = json.readValue(message.getBody(), Events.class);
        if (event == null || event.id() == null || event.type() == null || event.executeAt() == null
                || event.businessId() <= 0 || event.merchantId() <= 0
                || !UUID.fromString(event.id()).toString().equals(event.id())) {
            throw new IllegalArgumentException("消息字段无效");
        }
        if (event.type() != EventType.ORDER_TIMEOUT && (event.userId() == null || event.userId() <= 0)) {
            throw new IllegalArgumentException("消息用户无效");
        }
        var headers = message.getMessageProperties().getHeaders();
        Object key = headers.get(ConfirmedPublisher.GENERATION_HEADER);
        String generation = key == null
                ? UUID.nameUUIDFromBytes(("dead:" + event.id()).getBytes(StandardCharsets.UTF_8)).toString()
                : UUID.fromString(key.toString()).toString();
        Object retries = headers.get(ConfirmedPublisher.ATTEMPT_HEADER);
        if (retries != null && (!(retries instanceof Number count) || count.longValue() < 0
                || count.longValue() > Integer.MAX_VALUE - 1L)) {
            throw new IllegalArgumentException("消息重试次数无效");
        }
        int attempt = retries == null ? 0 : ((Number) retries).intValue();
        return new Delivery(event, generation, attempt);
    }

    private String queue(EventType eventType) {
        return switch (eventType) {
            case COUPON_CLAIM -> RabbitRoutes.CLAIM_QUEUE;
            case ORDER_TIMEOUT -> RabbitRoutes.TIMEOUT_QUEUE;
            case NEW_ORDER, ORDER_UPDATED, ORDER_URGED -> RabbitRoutes.NOTIFY_QUEUE;
        };
    }

    private void backOff() {
        try {
            TimeUnit.SECONDS.sleep(1);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void count(String outcome) {
        meters.counter("campusfood.rabbit.consume", "result", outcome).increment();
    }

    private record Delivery(Events event, String generation, int attempt) {}
}

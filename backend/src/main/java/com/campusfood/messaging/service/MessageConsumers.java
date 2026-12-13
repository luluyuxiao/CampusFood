package com.campusfood.messaging.service;

import static com.campusfood.messaging.RocketConfiguration.CONSUMER_GROUP;
import static com.campusfood.messaging.RocketConfiguration.EVENTS_TOPIC;
import static com.campusfood.messaging.RocketConfiguration.TIMEOUT_TOPIC;

import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.campusfood.order.service.OrderService;
import com.campusfood.websocket.OrderSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "campusfood.messaging.listeners-enabled", havingValue = "true", matchIfMissing = true)
public class MessageConsumers {
    private static final Logger log = LoggerFactory.getLogger(MessageConsumers.class);
    private final ClientServiceProvider client;
    private final ClientConfiguration configuration;
    private final ObjectMapper json;
    private final OrderService orders;
    private final OrderSocket sockets;
    private final OutboxService outbox;
    private final MeterRegistry meters;
    private PushConsumer consumer;

    MessageConsumers(ClientServiceProvider client, ClientConfiguration configuration, ObjectMapper json,
                     OrderService orders, OrderSocket sockets, OutboxService outbox, MeterRegistry meters) {
        this.client = client;
        this.configuration = configuration;
        this.json = json;
        this.orders = orders;
        this.sockets = sockets;
        this.outbox = outbox;
        this.meters = meters;
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void connect() {
        if (consumer != null) {
            return;
        }
        try {
            consumer = client.newPushConsumerBuilder().setClientConfiguration(configuration)
                    .setConsumerGroup(CONSUMER_GROUP).setConsumptionThreadCount(4)
                    .setSubscriptionExpressions(Map.of(TIMEOUT_TOPIC, FilterExpression.SUB_ALL,
                            EVENTS_TOPIC, FilterExpression.SUB_ALL)).setMessageListener(this::handle).build();
        } catch (ClientException | RuntimeException exception) {
            log.warn("RocketMQ 消费者等待重连 error={}", exception.toString());
        }
    }

    @PreDestroy
    synchronized void stop() throws IOException {
        if (consumer != null) {
            consumer.close();
        }
    }

    ConsumeResult handle(MessageView message) {
        Events event;
        String jobId;
        try {
            var body = message.getBody().asReadOnlyBuffer();
            byte[] bytes = new byte[body.remaining()];
            body.get(bytes);
            event = json.readValue(bytes, Events.class);
            jobId = UUID.fromString(message.getProperties().get("outboxId")).toString();
            if (event == null || event.type() == null || event.executeAt() == null
                    || !UUID.fromString(event.id()).toString().equals(event.id()) || event.merchantId() <= 0
                    || event.businessId() <= 0 || !message.getKeys().contains(event.id())
                    || !(event.type() == EventType.ORDER_TIMEOUT ? TIMEOUT_TOPIC : EVENTS_TOPIC).equals(message.getTopic())
                    || (event.type() != EventType.ORDER_TIMEOUT && (event.userId() == null || event.userId() <= 0))) {
                throw new IllegalArgumentException("业务事件字段无效");
            }
        } catch (IOException | RuntimeException invalid) {
            log.warn("RocketMQ 消息格式无效 id={}", message.getMessageId());
            return ConsumeResult.FAILURE;
        }
        try {
            if (event.type() == EventType.ORDER_TIMEOUT) {
                orders.expire(event.businessId());
            } else {
                sockets.notify(event.id(), event.type().name(), event.businessId(), event.merchantId(),
                        event.userId(), event.status());
            }
            meters.counter("campusfood.rocket.consume", "result", "processed").increment();
            return ConsumeResult.SUCCESS;
        } catch (RuntimeException exception) {
            log.warn("RocketMQ 消费失败 event={} attempt={} error={}", event.id(), message.getDeliveryAttempt(), exception.toString());
            if (message.getDeliveryAttempt() >= 5) {
                // 按投递任务去重。人工重放生成新的 jobId，同时保留原业务事件 ID。
                String failureId = UUID.nameUUIDFromBytes(("rocket:" + jobId).getBytes(StandardCharsets.UTF_8)).toString();
                try {
                    outbox.recordDead(failureId, event, message.getDeliveryAttempt());
                    meters.counter("campusfood.rocket.consume", "result", "archived").increment();
                    return ConsumeResult.SUCCESS;
                } catch (RuntimeException archiveFailure) {
                    log.warn("消费失败记录待重试 event={}", event.id(), archiveFailure);
                }
            }
            return ConsumeResult.FAILURE;
        }
    }
}

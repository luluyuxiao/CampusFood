package com.campusfood.messaging.service;

import static com.campusfood.messaging.RocketConfiguration.CONSUMER_GROUP;
import static com.campusfood.messaging.RocketConfiguration.EVENTS_TOPIC;
import static com.campusfood.messaging.RocketConfiguration.POINTS_GROUP;
import static com.campusfood.messaging.RocketConfiguration.SALES_GROUP;
import static com.campusfood.messaging.RocketConfiguration.TARGET_GROUP;
import static com.campusfood.messaging.RocketConfiguration.TIMEOUT_TOPIC;
import static com.campusfood.messaging.RocketConfiguration.subscribesTo;

import com.campusfood.common.DomainException;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.campusfood.order.service.OrderService;
import com.campusfood.points.service.PointsService;
import com.campusfood.sales.service.SalesService;
import com.campusfood.websocket.OrderSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.HashMap;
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
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "campusfood.messaging.listeners-enabled", havingValue = "true", matchIfMissing = true)
public class MessageConsumers {
    private static final Logger log = LoggerFactory.getLogger(MessageConsumers.class);
    private static final Map<String, FilterExpression> ORDER_TOPICS = Map.of(
            TIMEOUT_TOPIC, FilterExpression.SUB_ALL, EVENTS_TOPIC, FilterExpression.SUB_ALL);
    private static final Map<String, FilterExpression> SETTLEMENT_TOPICS = Map.of(
            EVENTS_TOPIC, new FilterExpression("NEW_ORDER || ORDER_UPDATED"));

    private final ClientServiceProvider client;
    private final ClientConfiguration configuration;
    private final ObjectMapper json;
    private final OrderService orders;
    private final OrderSocket sockets;
    private final OutboxService outbox;
    private final MeterRegistry meters;
    private final PointsService points;
    private final SalesService sales;
    private final Map<String, PushConsumer> consumers = new HashMap<>();

    MessageConsumers(ClientServiceProvider client, ClientConfiguration configuration, ObjectMapper json,
                     OrderService orders, OrderSocket sockets, OutboxService outbox, MeterRegistry meters,
                     PointsService points, SalesService sales) {
        this.client = client;
        this.configuration = configuration;
        this.json = json;
        this.orders = orders;
        this.sockets = sockets;
        this.outbox = outbox;
        this.meters = meters;
        this.points = points;
        this.sales = sales;
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void connect() {
        connect(CONSUMER_GROUP, ORDER_TOPICS);
        connect(POINTS_GROUP, SETTLEMENT_TOPICS);
        connect(SALES_GROUP, SETTLEMENT_TOPICS);
    }

    private void connect(String group, Map<String, FilterExpression> topics) {
        if (consumers.containsKey(group)) {
            return;
        }
        try {
            var consumer = client.newPushConsumerBuilder().setClientConfiguration(configuration)
                    .setConsumerGroup(group).setConsumptionThreadCount(4)
                    .setSubscriptionExpressions(topics).setMessageListener(message -> handle(group, message)).build();
            consumers.put(group, consumer);
        } catch (ClientException | RuntimeException exception) {
            log.warn("RocketMQ 消费者等待重连 group={} error={}", group, exception.toString());
        }
    }

    @PreDestroy
    synchronized void stop() {
        consumers.forEach((group, consumer) -> {
            try {
                consumer.close();
            } catch (IOException | RuntimeException exception) {
                log.warn("RocketMQ 消费者关闭异常 group={}", group, exception);
            }
        });
        consumers.clear();
    }

    ConsumeResult handle(String group, MessageView message) {
        Events event;
        String jobId;
        try {
            var body = message.getBody().asReadOnlyBuffer();
            byte[] bytes = new byte[body.remaining()];
            body.get(bytes);
            event = json.readValue(bytes, Events.class);
            jobId = UUID.fromString(message.getProperties().get("outboxId")).toString();
            String target = message.getProperties().get(TARGET_GROUP);
            if (event == null || event.type() == null || event.executeAt() == null
                    || !UUID.fromString(event.id()).toString().equals(event.id()) || event.merchantId() <= 0
                    || event.businessId() <= 0 || !message.getKeys().contains(event.id())
                    || !(event.type() == EventType.ORDER_TIMEOUT ? TIMEOUT_TOPIC : EVENTS_TOPIC).equals(message.getTopic())
                    || (event.type() != EventType.ORDER_TIMEOUT && (event.userId() == null || event.userId() <= 0))
                    || (target != null && !subscribesTo(target, event))) {
                throw new IllegalArgumentException("业务事件字段无效");
            }
            // 普通事件没有 targetGroup。定向重放只由指定组执行，其他组跳过，不触发重复通知。
            if ((target != null && !target.equals(group)) || !subscribesTo(group, event)) {
                return ConsumeResult.SUCCESS;
            }
        } catch (IOException | RuntimeException invalid) {
            log.warn("RocketMQ 消息格式无效 group={} id={}", group, message.getMessageId());
            return ConsumeResult.FAILURE;
        }
        try {
            // 分组调用各自的 Spring 事务代理。业务提交失败时仅本组返回 FAILURE。
            switch (group) {
                case POINTS_GROUP -> points.reconcile(event.businessId(), event.merchantId(), event.userId());
                case SALES_GROUP -> sales.reconcile(event.businessId(), event.merchantId(), event.userId());
                case CONSUMER_GROUP -> handleOrder(event);
                default -> throw new IllegalArgumentException("未知消费组");
            }
            meters.counter("campusfood.rocket.consume", "group", group, "result", "processed").increment();
            return ConsumeResult.SUCCESS;
        } catch (RuntimeException exception) {
            log.warn("RocketMQ 消费失败 group={} event={} attempt={}", group, event.id(), message.getDeliveryAttempt(), exception);
            if (message.getDeliveryAttempt() >= 5) {
                try {
                    outbox.recordDead(jobId, event, message.getDeliveryAttempt(), group, reason(exception));
                    meters.counter("campusfood.rocket.consume", "group", group, "result", "archived").increment();
                    return ConsumeResult.SUCCESS;
                } catch (RuntimeException archiveFailure) {
                    log.warn("消费失败记录待重试 group={} event={}", group, event.id(), archiveFailure);
                }
            }
            return ConsumeResult.FAILURE;
        }
    }

    private void handleOrder(Events event) {
        if (event.type() == EventType.ORDER_TIMEOUT) {
            orders.expire(event.businessId());
            return;
        }
        // 延迟送达的支付或催单事件只刷新当前状态，避免已退款的订单再次提醒商家接单。
        var current = orders.get(event.businessId(), event.userId(), event.merchantId());
        String status = current.status().name();
        EventType type = status.equals(event.status()) ? event.type() : EventType.ORDER_UPDATED;
        sockets.notify(event.id(), type.name(), event.businessId(), event.merchantId(), event.userId(), status);
    }

    private String reason(RuntimeException failure) {
        // 不把 JDBC SQL、连接地址或堆栈暴露给商家。
        if (failure instanceof DomainException domain) {
            return domain.getMessage();
        }
        String summary = switch (failure) {
            case DataIntegrityViolationException ignored -> "数据库约束冲突";
            case DataAccessException ignored -> "数据访问失败";
            default -> "订单事件处理失败";
        };
        return summary + "（" + failure.getClass().getSimpleName() + "）";
    }
}

package com.campusfood.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class ConfirmedPublisher {
    static final String ATTEMPT_HEADER = "cf-attempt";
    static final String GENERATION_HEADER = "cf-generation";
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final long confirmMillis;

    public ConfirmedPublisher(RabbitTemplate rabbit, ObjectMapper json, MeterRegistry metrics, Clock clock,
                              @Value("${campusfood.messaging.confirm-ms:2500}") long confirmMillis) {
        this.rabbit = rabbit;
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
        this.confirmMillis = confirmMillis;
    }

    public void publish(Events event) {
        String generation = UUID.randomUUID().toString();
        if (event.type() == EventType.ORDER_TIMEOUT) {
            long remaining = Duration.between(clock.instant(), event.executeAt()).toMillis();
            if (remaining > 0) {
                send(RabbitRoutes.DELAY, RabbitRoutes.DELAY_ORDER, event, generation, 0, remaining);
                return;
            }
        }
        send(RabbitRoutes.EVENTS, RabbitRoutes.event(event.type()), event, generation, 0, null);
    }

    void retry(Events event, String generation, int attempt) {
        send(RabbitRoutes.RETRIES, RabbitRoutes.event(event.type()), event, generation, attempt, null);
    }

    private void send(String exchange, String route, Events event, String generation, int attempt, Long ttl) {
        CorrelationData correlation = new CorrelationData();
        try {
            var builder = MessageBuilder.withBody(json.writeValueAsBytes(event))
                    .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                    .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                    .setMessageId(event.id())
                    .setHeader(GENERATION_HEADER, generation)
                    .setHeader(ATTEMPT_HEADER, attempt);
            if (ttl != null) {
                builder.setExpiration(Long.toString(ttl));
            }
            rabbit.send(exchange, route, builder.build(), correlation);
            var confirmation = correlation.getFuture().get(confirmMillis, TimeUnit.MILLISECONDS);
            // mandatory 的 Return 在关联 Future 完成前可见；Broker ACK 本身也可能伴随 NO_ROUTE。
            if (correlation.getReturned() != null) {
                throw new IllegalStateException("RabbitMQ Return: " + correlation.getReturned().getReplyText());
            }
            if (!confirmation.isAck()) {
                throw new IllegalStateException("RabbitMQ NACK: " + confirmation.getReason());
            }
            metrics.counter("campusfood.rabbit.publish", "result", "confirmed").increment();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw failed("RabbitMQ Confirm 被中断", exception);
        } catch (TimeoutException exception) {
            throw failed("RabbitMQ Confirm 超时，结果未知", exception);
        } catch (ExecutionException | JsonProcessingException | RuntimeException exception) {
            throw failed("RabbitMQ 投递失败: " + exception.getMessage(), exception);
        }
    }

    private IllegalStateException failed(String message, Exception exception) {
        metrics.counter("campusfood.rabbit.publish", "result", "failed").increment();
        return new IllegalStateException(message, exception);
    }
}

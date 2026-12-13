package com.campusfood.messaging.service;

import static com.campusfood.messaging.RocketConfiguration.EVENTS_TOPIC;
import static com.campusfood.messaging.RocketConfiguration.TIMEOUT_TOPIC;

import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.temporal.ChronoUnit;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

@Component
public class RocketPublisher {
    private final ClientServiceProvider client;
    private final Producer producer;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    RocketPublisher(ClientServiceProvider client, @Lazy Producer producer, ObjectMapper json, MeterRegistry meters) {
        this.client = client;
        this.producer = producer;
        this.json = json;
        this.meters = meters;
    }

    public void publish(String jobId, Events event) {
        try {
            producer.send(message(jobId, event));
            meters.counter("campusfood.rocket.publish", "result", "sent").increment();
        } catch (JsonProcessingException | ClientException | RuntimeException exception) {
            meters.counter("campusfood.rocket.publish", "result", "failed").increment();
            throw new IllegalStateException("RocketMQ 未确认投递 " + exception.getMessage(), exception);
        }
    }

    private Message message(String jobId, Events event) throws JsonProcessingException {
        var builder = client.newMessageBuilder().setKeys(event.id()).addProperty("outboxId", jobId)
                .setTag(event.type().name()).setBody(json.writeValueAsBytes(event));
        if (event.type() == EventType.ORDER_TIMEOUT) {
            // RocketMQ 用毫秒，MySQL 用微秒。向上取整，避免截断使检查提前。
            var at = event.executeAt().truncatedTo(ChronoUnit.MILLIS);
            long timestamp = at.equals(event.executeAt()) ? at.toEpochMilli() : at.toEpochMilli() + 1;
            return builder.setTopic(TIMEOUT_TOPIC).setDeliveryTimestamp(timestamp).build();
        }
        return builder.setTopic(EVENTS_TOPIC).build();
    }
}

package com.campusfood.messaging.service;

import com.campusfood.messaging.RocketConfiguration;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.UUID;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RocketPublisherTest {
    private final Producer producer = mock(Producer.class);
    private final RocketPublisher publisher = new RocketPublisher(ClientServiceProvider.loadService(), producer,
            new ObjectMapper().findAndRegisterModules(), new SimpleMeterRegistry());

    @Test
    void relayRetryPreservesOriginalDeadlineAndEventKey() throws Exception {
        var deadline = Instant.parse("2020-10-01T12:15:00.000001Z");
        var event = new Events(UUID.randomUUID().toString(), EventType.ORDER_TIMEOUT, 12, 1, null, null, deadline);
        when(producer.send(any())).thenThrow(new ClientException("missing receipt")).thenReturn(null);

        assertThatThrownBy(() -> publisher.publish(event.id(), event)).hasCauseInstanceOf(ClientException.class);
        publisher.publish(event.id(), event);

        var messages = ArgumentCaptor.forClass(Message.class);
        verify(producer, times(2)).send(messages.capture());
        for (Message message : messages.getAllValues()) {
            assertThat(message.getTopic()).isEqualTo(RocketConfiguration.TIMEOUT_TOPIC);
            assertThat(message.getDeliveryTimestamp()).contains(deadline.toEpochMilli() + 1);
            assertThat(message.getKeys()).containsExactly(event.id());
            assertThat(message.getProperties()).containsEntry("outboxId", event.id());
        }
    }

    @Test
    void statusNotificationIsNormalMessage() throws Exception {
        var event = new Events(UUID.randomUUID().toString(), EventType.ORDER_UPDATED, 12, 1, 2L, "READY", Instant.now());
        publisher.publish(event.id(), event);
        var message = ArgumentCaptor.forClass(Message.class);
        verify(producer).send(message.capture());
        assertThat(message.getValue().getTopic()).isEqualTo(RocketConfiguration.EVENTS_TOPIC);
        assertThat(message.getValue().getDeliveryTimestamp()).isEmpty();
    }
}

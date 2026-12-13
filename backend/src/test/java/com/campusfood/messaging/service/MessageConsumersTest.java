package com.campusfood.messaging.service;

import com.campusfood.messaging.RocketConfiguration;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.campusfood.order.service.OrderService;
import com.campusfood.websocket.OrderSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MessageConsumersTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final OrderService orders = mock(OrderService.class);
    private final OutboxService outbox = mock(OutboxService.class);
    private final MessageConsumers consumer = new MessageConsumers(null, null, json, orders, mock(OrderSocket.class),
            outbox, new SimpleMeterRegistry());
    private final Events event = new Events(UUID.randomUUID().toString(), EventType.ORDER_TIMEOUT, 1, 2, null, null, Instant.now());

    @Test
    void transactionFailureRetriesAndRedeliveryRechecksBusinessState() throws Exception {
        when(orders.expire(1)).thenThrow(new IllegalStateException("rollback")).thenReturn(true).thenReturn(false);
        var message = message(1);
        assertThat(consumer.handle(message)).isEqualTo(ConsumeResult.FAILURE);
        assertThat(consumer.handle(message)).isEqualTo(ConsumeResult.SUCCESS);
        assertThat(consumer.handle(message)).isEqualTo(ConsumeResult.SUCCESS);
        verify(orders, times(3)).expire(1);
        verifyNoInteractions(outbox);
    }

    @Test
    void exhaustedDeliveryMustCommitFailureRecordBeforeAck() throws Exception {
        var message = message(5);
        when(orders.expire(1)).thenThrow(new IllegalStateException("rollback"));
        doThrow(new IllegalStateException("db unavailable")).doNothing().when(outbox).recordDead(anyString(), eq(event), eq(5));
        assertThat(consumer.handle(message)).isEqualTo(ConsumeResult.FAILURE);
        assertThat(consumer.handle(message)).isEqualTo(ConsumeResult.SUCCESS);
        verify(outbox, times(2)).recordDead(anyString(), eq(event), eq(5));
    }

    private MessageView message(int attempt) throws Exception {
        var message = mock(MessageView.class);
        when(message.getTopic()).thenReturn(RocketConfiguration.TIMEOUT_TOPIC);
        when(message.getDeliveryAttempt()).thenReturn(attempt);
        when(message.getBody()).thenReturn(ByteBuffer.wrap(json.writeValueAsBytes(event)));
        when(message.getKeys()).thenReturn(List.of(event.id()));
        when(message.getProperties()).thenReturn(Map.of("outboxId", event.id()));
        return message;
    }
}

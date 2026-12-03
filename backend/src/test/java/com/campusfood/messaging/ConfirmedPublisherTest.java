package com.campusfood.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ConfirmedPublisherTest {
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final Instant now = Instant.parse("2026-10-01T10:00:00Z");
    private final ConfirmedPublisher publisher = new ConfirmedPublisher(rabbit,
            new ObjectMapper().findAndRegisterModules(), new SimpleMeterRegistry(), Clock.fixed(now, ZoneOffset.UTC), 50);

    @Test
    void routesUnexpiredOrderThroughTtlAndKeepsStableBusinessIdentity() {
        doAnswer(invocation -> {
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        Events event = new Events(UUID.randomUUID().toString(), EventType.ORDER_TIMEOUT, 12L, 1L, null, null,
                now.plusSeconds(30));
        publisher.publish(event);

        var body = ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq(RabbitRoutes.DELAY), eq(RabbitRoutes.DELAY_ORDER), body.capture(), any(CorrelationData.class));
        assertThat(body.getValue().getMessageProperties().getExpiration()).isEqualTo("30000");
        assertThat(body.getValue().getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
        assertThat(body.getValue().getMessageProperties().getMessageId()).isEqualTo(event.id());
    }

    @Test
    void ackWithMandatoryReturnIsNotSuccess() {
        doAnswer(invocation -> {
            Message body = invocation.getArgument(2);
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.setReturned(new ReturnedMessage(body, 312, "NO_ROUTE", RabbitRoutes.EVENTS, RabbitRoutes.NOTIFY));
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertThatThrownBy(() -> publisher.publish(notification())).hasMessageContaining("NO_ROUTE");
    }

    @Test
    void missingConfirmationIsUnknownAndSurfacesForRetry() {
        assertThatThrownBy(() -> publisher.publish(notification())).hasMessageContaining("结果未知");
    }

    private Events notification() {
        return new Events(UUID.randomUUID().toString(), EventType.NEW_ORDER, 12L, 1L, 2L, "PAID", now);
    }
}

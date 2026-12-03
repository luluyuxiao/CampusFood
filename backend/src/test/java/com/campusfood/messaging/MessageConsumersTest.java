package com.campusfood.messaging;

import com.campusfood.coupon.ClaimStatus;
import com.campusfood.coupon.CouponClaimTransactions;
import com.campusfood.order.OrderService;
import com.campusfood.websocket.OrderSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MessageConsumersTest {
    private static final String GENERATION = "d3224140-0700-4569-8086-04698b4a68f9";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final OrderService orders = mock(OrderService.class);
    private final CouponClaimTransactions coupons = mock(CouponClaimTransactions.class);
    private final ConfirmedPublisher publisher = mock(ConfirmedPublisher.class);
    private final OutboxService outbox = mock(OutboxService.class);
    private final Channel channel = mock(Channel.class);
    private final MessageConsumers consumer = new MessageConsumers(json, orders, coupons, mock(OrderSocket.class),
            publisher, outbox, new SimpleMeterRegistry(), 2);

    @Test
    void couponTransactionsReturnBeforeAckAndReplayedDeliveryUsesSameId() throws Exception {
        Events event = event(EventType.COUPON_CLAIM);
        when(coupons.complete(event)).thenReturn(ClaimStatus.SUCCEEDED);
        Message message = message(event, RabbitRoutes.CLAIM_QUEUE, 0);
        doThrow(new IOException("连接关闭")).doNothing().when(channel).basicAck(7, false);

        assertThatThrownBy(() -> consumer.handle(message, channel)).isInstanceOf(IOException.class);
        consumer.handle(message, channel);

        var flow = inOrder(coupons, channel);
        flow.verify(coupons).complete(event);
        flow.verify(channel).basicAck(7, false);
        flow.verify(coupons).complete(event);
        flow.verify(channel).basicAck(7, false);
    }

    @Test
    void transientFailurePublishesConfirmedRetryBeforeAcknowledgingOriginal() throws Exception {
        Events event = event(EventType.ORDER_TIMEOUT);
        when(orders.expire(event.businessId())).thenThrow(new IllegalStateException("事务失败"));

        consumer.handle(message(event, RabbitRoutes.TIMEOUT_QUEUE, 0), channel);

        var flow = inOrder(orders, publisher, channel);
        flow.verify(orders).expire(event.businessId());
        flow.verify(publisher).retry(event, GENERATION, 1);
        flow.verify(channel).basicAck(7, false);
    }

    @Test
    void failedRetryRoutingRetainsOriginalAndExhaustedMessageGoesToDeadLetterQueue() throws Exception {
        Events event = event(EventType.ORDER_TIMEOUT);
        when(orders.expire(event.businessId())).thenThrow(new IllegalStateException("事务失败"));
        doThrow(new IllegalStateException("Confirm 超时")).when(publisher).retry(event, GENERATION, 1);

        consumer.handle(message(event, RabbitRoutes.TIMEOUT_QUEUE, 0), channel);
        consumer.handle(message(event, RabbitRoutes.TIMEOUT_QUEUE, 2), channel);

        verify(channel).basicNack(7, false, true);
        verify(channel).basicReject(7, false);
        verify(publisher, times(1)).retry(event, GENERATION, 1);
    }

    @Test
    void recordsDeadDeliveryBeforeAcknowledgingIt() throws Exception {
        Events event = event(EventType.COUPON_CLAIM);

        consumer.archiveFailure(message(event, RabbitRoutes.DEAD_QUEUE, 2), channel);

        var flow = inOrder(outbox, channel);
        flow.verify(outbox).recordDead(GENERATION, event, 2);
        flow.verify(channel).basicAck(7, false);
    }

    private Events event(EventType type) {
        return new Events(UUID.randomUUID().toString(), type, 1, 2, 3L, null,
                Instant.parse("2026-12-03T00:00:00Z"));
    }

    private Message message(Events event, String queue, int attempt) throws Exception {
        Message message = MessageBuilder.withBody(json.writeValueAsBytes(event))
                .setHeader(ConfirmedPublisher.ATTEMPT_HEADER, attempt)
                .setHeader(ConfirmedPublisher.GENERATION_HEADER, GENERATION).build();
        message.getMessageProperties().setConsumerQueue(queue);
        message.getMessageProperties().setDeliveryTag(7);
        return message;
    }
}

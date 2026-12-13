package com.campusfood.messaging.service;

import com.campusfood.messaging.mapper.OutboxMapper;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.campusfood.order.model.OrderModels;
import com.campusfood.order.service.OrderService;
import com.campusfood.points.service.PointsService;
import com.campusfood.sales.service.SalesService;
import com.campusfood.websocket.OrderSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.consumer.PushConsumerBuilder;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

import static com.campusfood.messaging.RocketConfiguration.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MessageConsumersTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final OrderService orders = mock(OrderService.class);
    private final OutboxService outbox = mock(OutboxService.class);
    private final OrderSocket sockets = mock(OrderSocket.class);
    private final PointsService points = mock(PointsService.class);
    private final SalesService sales = mock(SalesService.class);
    private final ClientServiceProvider client = mock(ClientServiceProvider.class);
    private final MessageConsumers consumer = new MessageConsumers(client, mock(ClientConfiguration.class), json,
            orders, sockets, outbox, new SimpleMeterRegistry(), points, sales);
    private final Events event = new Events(UUID.randomUUID().toString(), EventType.ORDER_TIMEOUT, 1, 2, null, null, Instant.now());
    private final Events paid = new Events(UUID.randomUUID().toString(), EventType.NEW_ORDER, 1, 2, 3L, "PAID", Instant.now());

    @Test
    void subscribersOnlyReconnectFailedGroupsAndExcludeTimeoutFromProjections() throws Exception {
        var builder = mock(PushConsumerBuilder.class, RETURNS_SELF);
        var notifications = mock(PushConsumer.class);
        var salesSubscription = mock(PushConsumer.class);
        var pointsSubscription = mock(PushConsumer.class);
        when(client.newPushConsumerBuilder()).thenReturn(builder);
        when(builder.build()).thenReturn(notifications).thenThrow(new ClientException("points unavailable"))
                .thenReturn(salesSubscription, pointsSubscription);
        consumer.connect();
        consumer.connect();
        verify(builder).setConsumerGroup(CONSUMER_GROUP);
        verify(builder, times(2)).setConsumerGroup(POINTS_GROUP);
        verify(builder).setConsumerGroup(SALES_GROUP);
        verify(builder).setSubscriptionExpressions(Map.of(TIMEOUT_TOPIC, FilterExpression.SUB_ALL,
                EVENTS_TOPIC, FilterExpression.SUB_ALL));
        verify(builder, times(3)).setSubscriptionExpressions(Map.of(EVENTS_TOPIC, new FilterExpression("NEW_ORDER || ORDER_UPDATED")));
        consumer.stop();
        verify(notifications).close();
        verify(pointsSubscription).close();
        verify(salesSubscription).close();
    }

    @Test
    void transactionFailureRetriesAndRedeliveryRechecksBusinessState() throws Exception {
        when(orders.expire(1)).thenThrow(new IllegalStateException("rollback")).thenReturn(true).thenReturn(false);
        var message = message(event, 1);
        assertThat(consumer.handle(CONSUMER_GROUP, message)).isEqualTo(ConsumeResult.FAILURE);
        assertThat(consumer.handle(CONSUMER_GROUP, message)).isEqualTo(ConsumeResult.SUCCESS);
        assertThat(consumer.handle(CONSUMER_GROUP, message)).isEqualTo(ConsumeResult.SUCCESS);
        verify(orders, times(3)).expire(1);
        verifyNoInteractions(outbox);
    }

    @Test
    void exhaustedDeliveryMustCommitFailureRecordBeforeAck() throws Exception {
        var message = message(event, 5);
        when(orders.expire(1)).thenThrow(new IllegalStateException("rollback"));
        doThrow(new IllegalStateException("db unavailable")).doNothing().when(outbox)
                .recordDead(eq(event.id()), eq(event), eq(5), eq(CONSUMER_GROUP), anyString());
        assertThat(consumer.handle(CONSUMER_GROUP, message)).isEqualTo(ConsumeResult.FAILURE);
        assertThat(consumer.handle(CONSUMER_GROUP, message)).isEqualTo(ConsumeResult.SUCCESS);
        verify(outbox, times(2)).recordDead(eq(event.id()), eq(event), eq(5), eq(CONSUMER_GROUP), anyString());
    }

    @Test
    void singleFailedGroupDoesNotBlockOtherSubscribersAndOnlyItRunsOnReplay() throws Exception {
        var first = message(paid, 5);
        when(orders.get(1L, 3L, 2L)).thenReturn(order(OrderModels.Status.PAID));
        doThrow(new DataIntegrityViolationException("sensitive SQL")).doNothing().when(points).reconcile(1, 2, 3);
        for (String group : List.of(POINTS_GROUP, CONSUMER_GROUP, SALES_GROUP)) {
            assertThat(consumer.handle(group, first)).isEqualTo(ConsumeResult.SUCCESS);
        }
        verify(outbox).recordDead(eq(paid.id()), eq(paid), eq(5), eq(POINTS_GROUP),
                eq("数据库约束冲突（DataIntegrityViolationException）"));
        var replay = message(paid, 1);
        when(replay.getProperties()).thenReturn(Map.of("outboxId", UUID.randomUUID().toString(), TARGET_GROUP, POINTS_GROUP));
        for (String group : List.of(CONSUMER_GROUP, POINTS_GROUP, SALES_GROUP)) {
            assertThat(consumer.handle(group, replay)).isEqualTo(ConsumeResult.SUCCESS);
        }
        verify(points, times(2)).reconcile(1, 2, 3);
        verify(sales).reconcile(1, 2, 3);
        verify(sockets).notify(paid.id(), "NEW_ORDER", 1, 2, 3, "PAID");
        verifyNoMoreInteractions(points, sales, sockets, outbox);
    }

    @Test
    void projectionsIgnoreUnrelatedUpdatesAndReconcileCancellation() throws Exception {
        for (String group : List.of(POINTS_GROUP, SALES_GROUP)) {
            for (String status : List.of("READY", "CANCELLED")) {
                var update = new Events(UUID.randomUUID().toString(), EventType.ORDER_UPDATED, 1, 2, 3L, status, Instant.now());
                assertThat(consumer.handle(group, message(update, 1))).isEqualTo(ConsumeResult.SUCCESS);
            }
        }
        verify(points).reconcile(1, 2, 3);
        verify(sales).reconcile(1, 2, 3);
        verifyNoInteractions(orders, sockets, outbox);
    }

    @Test
    void latePaymentNotificationShowsRefundedOrderState() throws Exception {
        when(orders.get(1L, 3L, 2L)).thenReturn(order(OrderModels.Status.CANCELLED));
        assertThat(consumer.handle(CONSUMER_GROUP, message(paid, 1))).isEqualTo(ConsumeResult.SUCCESS);
        verify(sockets).notify(paid.id(), "ORDER_UPDATED", 1, 2, 3, "CANCELLED");
    }

    @Test
    void archivalDeduplicationKeyIncludesBothJobAndGroup() {
        var mapper = mock(OutboxMapper.class);
        var archive = new OutboxService(mapper, json, Clock.systemUTC());
        for (String group : List.of(POINTS_GROUP, POINTS_GROUP, SALES_GROUP)) {
            archive.recordDead(paid.id(), paid, 5, group, "failure");
        }
        archive.recordDead(UUID.randomUUID().toString(), paid, 5, POINTS_GROUP, "failure");
        var ids = ArgumentCaptor.forClass(String.class);
        verify(mapper, times(4)).recordDead(ids.capture(), eq(paid), anyString(), eq(5), anyString(), eq("failure"));
        var keys = ids.getAllValues();
        assertThat(keys.get(0)).isEqualTo(keys.get(1));
        assertThat(keys.subList(1, 4)).doesNotHaveDuplicates();
    }

    private OrderModels.Order order(OrderModels.Status status) {
        return new OrderModels.Order(1, 2, "商家", status, null, null, null, null, null, paid.executeAt(),
                "", null, null, List.of(), null);
    }

    private MessageView message(Events event, int attempt) throws Exception {
        var message = mock(MessageView.class);
        when(message.getTopic()).thenReturn(event.type() == EventType.ORDER_TIMEOUT ? TIMEOUT_TOPIC : EVENTS_TOPIC);
        when(message.getDeliveryAttempt()).thenReturn(attempt);
        when(message.getBody()).thenReturn(ByteBuffer.wrap(json.writeValueAsBytes(event)));
        when(message.getKeys()).thenReturn(List.of(event.id()));
        when(message.getProperties()).thenReturn(Map.of("outboxId", event.id()));
        return message;
    }
}

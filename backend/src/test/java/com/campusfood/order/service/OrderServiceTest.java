package com.campusfood.order.service;

import com.campusfood.common.DomainException;
import com.campusfood.messaging.service.OutboxService;
import com.campusfood.order.mapper.CartMapper;
import com.campusfood.order.mapper.InventoryMapper;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.model.OrderModels.OrderRow;
import com.campusfood.order.model.OrderModels.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OrderServiceTest {
    private final OrderMapper orders = mock(OrderMapper.class);
    private final InventoryMapper inventory = mock(InventoryMapper.class);
    private final OutboxService outbox = mock(OutboxService.class);
    private final OrderService service = new OrderService(orders, mock(CartMapper.class), mock(CartService.class),
            inventory, outbox, mock(PickupService.class), 900);

    @BeforeEach
    void setUp() {
        when(orders.lock(1L, null, null)).thenReturn(pendingOrder());
        when(orders.lock(1L, 2L, null)).thenReturn(pendingOrder());
    }

    @Test
    void earlyTimeoutMessageLeavesResourcesUntouched() {
        when(orders.cancelDue(1L)).thenReturn(0);
        assertFalse(service.expire(1L));
        verifyNoInteractions(inventory, outbox);
    }

    @Test
    void failedPaymentDeadlineCheckDoesNotPublishNewOrder() {
        when(orders.pay(1L)).thenReturn(0);
        DomainException error = assertThrows(DomainException.class, () -> service.pay(1L, 2L));
        assertEquals("PAYMENT_EXPIRED", error.code());
        verifyNoInteractions(inventory, outbox);
    }

    private OrderRow pendingOrder() {
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 3, 5, 0);
        BigDecimal total = BigDecimal.TEN;
        return new OrderRow(1L, 2L, 3L, "校园一食堂", Status.PENDING_PAYMENT, total, BigDecimal.ZERO, total,
                createdAt.plusMinutes(15), createdAt, null, "", null, null, null);
    }
}

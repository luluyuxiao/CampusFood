CREATE TABLE inventory_movement (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    item_type VARCHAR(12) NOT NULL,
    item_id BIGINT NOT NULL,
    delta INT NOT NULL,
    stock_after INT NOT NULL,
    reason VARCHAR(24) NOT NULL,
    order_id BIGINT NULL,
    actor_type VARCHAR(12) NOT NULL,
    actor_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    -- One release per order SKU across user cancellation, expiry and merchant rejection.
    order_effect VARCHAR(8) GENERATED ALWAYS AS (
        CASE WHEN reason = 'ORDER_RESERVED' THEN 'RESERVE'
             WHEN reason IN ('USER_CANCELLED', 'ORDER_EXPIRED', 'MERCHANT_REJECTED') THEN 'RELEASE'
        END
    ) STORED,
    UNIQUE KEY uk_movement_order_effect (order_id, item_type, item_id, order_effect),
    KEY ix_movement_product_time (merchant_id, item_type, item_id, created_at, id),
    CONSTRAINT fk_movement_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT fk_movement_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT ck_movement_type CHECK (item_type IN ('DISH', 'SETMEAL')),
    CONSTRAINT ck_movement_stock CHECK (stock_after >= 0),
    CONSTRAINT ck_movement_actor CHECK (
        (actor_type = 'SYSTEM' AND actor_id IS NULL)
        OR (actor_type IN ('EMPLOYEE', 'USER') AND actor_id IS NOT NULL)
    ),
    CONSTRAINT ck_movement_cause CHECK (
        (reason = 'OPENING_BALANCE' AND order_id IS NULL AND delta = stock_after AND actor_type = 'SYSTEM')
        OR (reason = 'PRODUCT_CREATED' AND order_id IS NULL AND delta = stock_after AND actor_type IN ('SYSTEM', 'EMPLOYEE'))
        OR (reason = 'MANUAL_ADJUSTMENT' AND order_id IS NULL AND delta <> 0 AND actor_type = 'EMPLOYEE')
        OR (reason = 'ORDER_RESERVED' AND order_id IS NOT NULL AND delta < 0 AND actor_type = 'USER')
        OR (reason = 'USER_CANCELLED' AND order_id IS NOT NULL AND delta > 0 AND actor_type = 'USER')
        OR (reason = 'ORDER_EXPIRED' AND order_id IS NOT NULL AND delta > 0 AND actor_type = 'SYSTEM')
        OR (reason = 'MERCHANT_REJECTED' AND order_id IS NOT NULL AND delta > 0 AND actor_type = 'EMPLOYEE')
    )
);

-- Run with the previous version's stock writers stopped. Only the observed balance is known.
INSERT INTO inventory_movement (merchant_id, item_type, item_id, delta, stock_after, reason, actor_type, created_at)
SELECT merchant_id, 'DISH', id, stock, stock, 'OPENING_BALANCE', 'SYSTEM', UTC_TIMESTAMP(6) FROM dish
UNION ALL
SELECT merchant_id, 'SETMEAL', id, stock, stock, 'OPENING_BALANCE', 'SYSTEM', UTC_TIMESTAMP(6) FROM setmeal;

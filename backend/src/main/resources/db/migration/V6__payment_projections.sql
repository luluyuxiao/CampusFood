-- 暂停旧版写入和消费后迁移。旧版消费归档和已创建的重放任务均属于订单组。
ALTER TABLE message_dead_letter
    ADD COLUMN consumer_group VARCHAR(64) NOT NULL DEFAULT 'campusfood_order_consumers';
ALTER TABLE message_outbox ADD COLUMN target_group VARCHAR(64) NULL;
UPDATE message_outbox m JOIN message_dead_letter d ON d.replay_outbox_id = m.id
SET m.target_group = d.consumer_group
WHERE d.event_type <> 'COUPON_CLAIM';

CREATE TABLE points_ledger (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    delta BIGINT NOT NULL,
    reason VARCHAR(12) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_points_order_reason (order_id, reason),
    KEY ix_points_user_time (user_id, created_at DESC, id DESC),
    CONSTRAINT fk_points_user FOREIGN KEY (user_id) REFERENCES `user` (id),
    CONSTRAINT fk_points_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT ck_points_delta CHECK ((reason = 'PAYMENT' AND delta > 0) OR (reason = 'REFUND' AND delta < 0))
);

CREATE TABLE sales_order_record (
    order_id BIGINT NOT NULL PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    amount DECIMAL(14,2) NOT NULL,
    sales_date DATE NOT NULL,
    status VARCHAR(12) NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    KEY ix_sales_merchant_day (merchant_id, sales_date, status),
    CONSTRAINT fk_sales_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT fk_sales_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_sales_status CHECK (status IN ('COUNTED', 'REFUNDED') AND amount >= 0)
);

CREATE TABLE merchant_daily_sales (
    merchant_id BIGINT NOT NULL,
    sales_date DATE NOT NULL,
    revenue DECIMAL(22,2) NOT NULL,
    paid_orders BIGINT NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (merchant_id, sales_date),
    CONSTRAINT fk_sales_day_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_sales_day CHECK (revenue >= 0 AND paid_orders >= 0)
);

CREATE TABLE merchant_daily_item_sales (
    merchant_id BIGINT NOT NULL,
    sales_date DATE NOT NULL,
    item_type VARCHAR(12) NOT NULL,
    item_id BIGINT NOT NULL,
    quantity BIGINT NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (merchant_id, sales_date, item_type, item_id),
    KEY ix_item_sales_rank (merchant_id, sales_date, quantity DESC, item_type DESC, item_id DESC),
    CONSTRAINT fk_item_sales_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT ck_item_sales CHECK (item_type IN ('DISH', 'SETMEAL') AND quantity >= 0)
);

-- 已退款订单保留收支两笔流水及 REFUNDED 终态，不计入净销售。积分时间取原业务时间。
INSERT INTO points_ledger (user_id, order_id, delta, reason, created_at)
SELECT o.user_id, p.order_id, FLOOR(p.amount), 'PAYMENT', p.paid_at
FROM payment_record p JOIN orders o ON o.id = p.order_id
WHERE p.amount >= 1;

INSERT INTO points_ledger (user_id, order_id, delta, reason, created_at)
SELECT o.user_id, p.order_id, -FLOOR(p.amount), 'REFUND', p.refunded_at
FROM payment_record p JOIN orders o ON o.id = p.order_id
WHERE p.status = 'REFUNDED' AND p.amount >= 1;

-- 订单、支付时间以 UTC 保存，校园营业日采用上海时间。
INSERT INTO sales_order_record (order_id, merchant_id, amount, sales_date, status)
SELECT p.order_id, o.merchant_id, p.amount, DATE(p.paid_at + INTERVAL 8 HOUR),
       IF(p.status = 'REFUNDED', 'REFUNDED', 'COUNTED')
FROM payment_record p JOIN orders o ON o.id = p.order_id;

INSERT INTO merchant_daily_sales (merchant_id, sales_date, revenue, paid_orders)
SELECT merchant_id, sales_date, SUM(amount), COUNT(*)
FROM sales_order_record WHERE status = 'COUNTED'
GROUP BY merchant_id, sales_date;

INSERT INTO merchant_daily_item_sales (merchant_id, sales_date, item_type, item_id, quantity)
SELECT s.merchant_id, s.sales_date, d.item_type, d.item_id, SUM(d.quantity)
FROM sales_order_record s JOIN order_detail d ON d.order_id = s.order_id
WHERE s.status = 'COUNTED'
GROUP BY s.merchant_id, s.sales_date, d.item_type, d.item_id;

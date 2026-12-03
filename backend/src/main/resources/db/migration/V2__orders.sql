CREATE TABLE shopping_cart (
    user_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    item_type VARCHAR(12) NOT NULL,
    item_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    PRIMARY KEY (user_id, merchant_id, item_type, item_id),
    CONSTRAINT fk_cart_user FOREIGN KEY (user_id) REFERENCES `user` (id),
    CONSTRAINT fk_cart_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT chk_cart_type CHECK (item_type IN ('DISH', 'SETMEAL')),
    CONSTRAINT chk_cart_qty CHECK (quantity BETWEEN 1 AND 99)
);

CREATE TABLE orders (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    request_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_coupon_id BIGINT NULL,
    status VARCHAR(20) NOT NULL,
    subtotal DECIMAL(14, 2) NOT NULL,
    discount DECIMAL(14, 2) NOT NULL,
    total DECIMAL(14, 2) NOT NULL,
    remark VARCHAR(250) NOT NULL,
    cancel_reason VARCHAR(250) NULL,
    created_at DATETIME(6) NOT NULL,
    expire_at DATETIME(6) NOT NULL,
    paid_at DATETIME(6) NULL,
    last_urged_at DATETIME(6) NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_orders_user_request (user_id, request_key),
    KEY idx_orders_user_id (user_id, id),
    KEY idx_orders_merchant_id (merchant_id, id),
    KEY idx_orders_expire (status, expire_at, id),
    KEY idx_orders_merchant_created (merchant_id, created_at),
    KEY idx_orders_merchant_paid (merchant_id, paid_at),
    CONSTRAINT fk_orders_user FOREIGN KEY (user_id) REFERENCES `user` (id),
    CONSTRAINT fk_orders_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT chk_order_status CHECK (status IN (
        'PENDING_PAYMENT', 'PAID', 'PREPARING', 'READY', 'COMPLETED', 'CANCELLED'
    )),
    CONSTRAINT chk_order_amount CHECK (subtotal >= 0 AND discount >= 0 AND total = subtotal - discount AND total >= 0)
);

CREATE TABLE order_detail (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    item_type VARCHAR(12) NOT NULL,
    item_id BIGINT NOT NULL,
    item_name VARCHAR(120) NOT NULL,
    unit_price DECIMAL(12, 2) NOT NULL,
    quantity INT NOT NULL,
    UNIQUE KEY uk_order_detail_sku (order_id, item_type, item_id),
    CONSTRAINT fk_order_detail_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT chk_order_detail_type CHECK (item_type IN ('DISH', 'SETMEAL')),
    CONSTRAINT chk_order_detail_qty CHECK (quantity BETWEEN 1 AND 99)
);

CREATE TABLE payment_record (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    payment_reference VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount DECIMAL(14, 2) NOT NULL,
    status VARCHAR(12) NOT NULL,
    paid_at DATETIME(6) NOT NULL,
    refunded_at DATETIME(6) NULL,
    UNIQUE KEY uk_payment_order (order_id),
    UNIQUE KEY uk_payment_reference (payment_reference),
    CONSTRAINT fk_payment_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT chk_payment_status CHECK (status IN ('SUCCEEDED', 'REFUNDED'))
);

CREATE TABLE review (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    order_detail_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    item_type VARCHAR(12) NOT NULL,
    item_id BIGINT NOT NULL,
    rating INT NOT NULL,
    comment VARCHAR(500) NOT NULL,
    visible BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_review_detail (order_detail_id),
    KEY idx_review_merchant (merchant_id, id),
    KEY idx_review_public (merchant_id, item_type, item_id, visible, id),
    CONSTRAINT fk_review_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT fk_review_order_detail FOREIGN KEY (order_detail_id) REFERENCES order_detail (id),
    CONSTRAINT fk_review_user FOREIGN KEY (user_id) REFERENCES `user` (id),
    CONSTRAINT fk_review_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT chk_review_rating CHECK (rating BETWEEN 1 AND 5)
);

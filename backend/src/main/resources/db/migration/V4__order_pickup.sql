ALTER TABLE orders
    ADD COLUMN pickup_digest BINARY(32) NULL,
    ADD COLUMN pickup_expires_at DATETIME(6) NULL,
    ADD COLUMN pickup_redeemed_at DATETIME(6) NULL,
    ADD COLUMN pickup_employee_id BIGINT NULL,
    ADD UNIQUE KEY uk_order_pickup_digest (pickup_digest),
    ADD CONSTRAINT fk_order_pickup_employee FOREIGN KEY (pickup_employee_id) REFERENCES employee (id);

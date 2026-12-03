CREATE TABLE coupon_activity (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    title VARCHAR(100) NOT NULL,
    amount DECIMAL(10,2) NOT NULL,
    min_amount DECIMAL(10,2) NOT NULL,
    stock INT NOT NULL,
    total_stock INT NOT NULL,
    start_at DATETIME(6) NOT NULL,
    end_at DATETIME(6) NOT NULL,
    valid_until DATETIME(6) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    synced_revision BIGINT NOT NULL DEFAULT 0,
    initialized BOOLEAN NOT NULL DEFAULT FALSE,
    next_warm_at DATETIME(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_coupon_activity_merchant_start (merchant_id, start_at, id),
    KEY idx_coupon_activity_warm (next_warm_at, id),
    CONSTRAINT fk_coupon_activity_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT chk_coupon_activity_stock CHECK (stock BETWEEN 0 AND total_stock),
    CONSTRAINT chk_coupon_activity_prices CHECK (amount > 0 AND min_amount >= 0),
    CONSTRAINT chk_coupon_activity_times CHECK (start_at < end_at AND end_at < valid_until)
);

CREATE TABLE user_coupon (
    id BIGINT NOT NULL AUTO_INCREMENT,
    activity_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
    valid_until DATETIME(6) NOT NULL,
    locked_order_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_activity_user (activity_id, user_id),
    KEY idx_user_coupon_user_id (user_id, id),
    CONSTRAINT fk_user_coupon_activity FOREIGN KEY (activity_id) REFERENCES coupon_activity (id),
    CONSTRAINT fk_user_coupon_user FOREIGN KEY (user_id) REFERENCES `user` (id),
    CONSTRAINT chk_user_coupon_status CHECK (status IN ('AVAILABLE', 'LOCKED', 'USED'))
);

CREATE TABLE coupon_claim_request (
    request_id CHAR(36) NOT NULL,
    activity_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    message VARCHAR(160) NULL,
    accepted_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    redis_synced BOOLEAN NOT NULL DEFAULT FALSE,
    next_sync_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (request_id),
    KEY idx_coupon_claim_sync (redis_synced, next_sync_at, request_id),
    CONSTRAINT chk_coupon_claim_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED'))
);

CREATE TABLE message_outbox (
    id CHAR(36) NOT NULL,
    business_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_error VARCHAR(400) NULL,
    lease_token CHAR(36) NULL,
    PRIMARY KEY (id),
    KEY idx_outbox_due (status, next_attempt_at, id),
    KEY idx_outbox_merchant_created (merchant_id, created_at DESC, id),
    CONSTRAINT fk_outbox_merchant FOREIGN KEY (merchant_id) REFERENCES merchant (id),
    CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'DEAD'))
);

CREATE TABLE message_dead_letter (
    id CHAR(36) NOT NULL,
    event_id CHAR(36) NOT NULL,
    business_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload JSON NOT NULL,
    attempts INT NOT NULL,
    last_error VARCHAR(400) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    replayed_at DATETIME(6) NULL,
    replay_outbox_id CHAR(36) NULL,
    PRIMARY KEY (id),
    KEY idx_dead_merchant_pending (merchant_id, replayed_at, created_at DESC, id),
    CONSTRAINT fk_dead_replay_outbox FOREIGN KEY (replay_outbox_id) REFERENCES message_outbox (id)
);

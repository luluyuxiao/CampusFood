CREATE TABLE merchant (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    name VARCHAR(80) NOT NULL,
    description VARCHAR(300) NOT NULL DEFAULT '',
    address VARCHAR(150) NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE `user` (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    username VARCHAR(32) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    display_name VARCHAR(40) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    auth_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_user_username UNIQUE (username)
);

CREATE TABLE employee (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    username VARCHAR(32) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    display_name VARCHAR(40) NOT NULL,
    role VARCHAR(12) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    auth_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_employee_username UNIQUE (username),
    KEY ix_employee_merchant (merchant_id, id),
    CONSTRAINT fk_employee_merchant FOREIGN KEY (merchant_id) REFERENCES merchant(id),
    CONSTRAINT ck_employee_role CHECK (role IN ('STAFF', 'ADMIN'))
);

CREATE TABLE category (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    name VARCHAR(60) NOT NULL,
    sort SMALLINT NOT NULL DEFAULT 0,
    CONSTRAINT uk_category_merchant_name UNIQUE (merchant_id, name),
    CONSTRAINT uk_category_id_merchant UNIQUE (id, merchant_id),
    KEY ix_category_merchant_sort (merchant_id, sort, id),
    CONSTRAINT fk_category_merchant FOREIGN KEY (merchant_id) REFERENCES merchant(id)
);

CREATE TABLE dish (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    name VARCHAR(80) NOT NULL,
    description VARCHAR(400) NOT NULL DEFAULT '',
    image_url VARCHAR(512) NOT NULL DEFAULT '',
    price DECIMAL(9,2) NOT NULL,
    stock INT NOT NULL,
    available BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    KEY ix_dish_merchant_category (merchant_id, category_id, id),
    KEY ix_dish_category_fk (category_id, merchant_id),
    CONSTRAINT uk_dish_id_merchant UNIQUE (id, merchant_id),
    CONSTRAINT fk_dish_category FOREIGN KEY (category_id, merchant_id) REFERENCES category(id, merchant_id),
    CONSTRAINT ck_dish_stock CHECK (stock >= 0),
    CONSTRAINT ck_dish_price CHECK (price > 0)
);

CREATE TABLE setmeal (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    name VARCHAR(80) NOT NULL,
    description VARCHAR(400) NOT NULL DEFAULT '',
    image_url VARCHAR(512) NOT NULL DEFAULT '',
    price DECIMAL(9,2) NOT NULL,
    stock INT NOT NULL,
    available BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    KEY ix_setmeal_merchant_category (merchant_id, category_id, id),
    KEY ix_setmeal_category_fk (category_id, merchant_id),
    CONSTRAINT uk_setmeal_id_merchant UNIQUE (id, merchant_id),
    CONSTRAINT fk_setmeal_category FOREIGN KEY (category_id, merchant_id) REFERENCES category(id, merchant_id),
    CONSTRAINT ck_setmeal_stock CHECK (stock >= 0),
    CONSTRAINT ck_setmeal_price CHECK (price > 0)
);

CREATE TABLE setmeal_dish (
    merchant_id BIGINT NOT NULL,
    setmeal_id BIGINT NOT NULL,
    dish_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    PRIMARY KEY (setmeal_id, dish_id),
    KEY ix_setmeal_dish_bundle_fk (setmeal_id, merchant_id),
    KEY ix_setmeal_dish_dish_fk (dish_id, merchant_id),
    CONSTRAINT fk_setmeal_dish_bundle FOREIGN KEY (setmeal_id, merchant_id) REFERENCES setmeal(id, merchant_id),
    CONSTRAINT fk_setmeal_dish_dish FOREIGN KEY (dish_id, merchant_id) REFERENCES dish(id, merchant_id),
    CONSTRAINT ck_setmeal_dish_quantity CHECK (quantity BETWEEN 1 AND 99)
);

CREATE TABLE catalog_invalidation (
    merchant_id BIGINT PRIMARY KEY,
    change_token CHAR(36) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL,
    KEY ix_catalog_retry (next_attempt_at, merchant_id)
);

CREATE TABLE demo_seed (
    id INT PRIMARY KEY
);

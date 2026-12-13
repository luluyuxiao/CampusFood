-- 待接单摘要按本店、PAID 过滤，按支付时间和订单 ID 取最早的超时订单。
CREATE INDEX idx_orders_merchant_pending ON orders (merchant_id, status, paid_at, id);

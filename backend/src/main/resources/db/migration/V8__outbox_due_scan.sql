-- 旧索引按 status 分段。把两种可领状态的到期时间合并为一条有序范围，
-- 避免 ORDER BY 跨两段排序时锁到 LIMIT 之外的消息。历史领券任务保留在原表。
ALTER TABLE message_outbox
    ADD COLUMN relay_active TINYINT GENERATED ALWAYS AS (
        status IN ('PENDING', 'SENDING') AND event_type <> 'COUPON_CLAIM'
    ) VIRTUAL,
    ADD INDEX idx_outbox_relay_due (relay_active, next_attempt_at, id);

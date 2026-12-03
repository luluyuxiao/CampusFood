-- 初始化 Redis 与提交 MySQL 标记之间崩溃时，活动一直处于不可领取状态，调度器可重试。
if redis.call('TYPE', KEYS[1])['ok'] ~= 'hash'
        or redis.call('TYPE', KEYS[2])['ok'] ~= 'hash'
        or redis.call('HGET', KEYS[2], '_state') ~= '1' then
    return 0
end
if tonumber(redis.call('HGET', KEYS[1], 'revision') or '0') < tonumber(ARGV[1]) then
    return 0
end
redis.call('HSET', KEYS[1], 'ready', '1')
return 1

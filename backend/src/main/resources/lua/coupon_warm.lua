-- 初次先写 ready=0。只有 MySQL 已持久化初始化标记才可打开，以免初次回填尚未记录就接单。
local function key_type(key, expected)
    local actual = redis.call('TYPE', key)['ok']
    return actual == 'none' or actual == expected
end
local function integer(value)
    local number = tonumber(value)
    if not number or number < 0 or number > 9007199254740991 or number % 1 ~= 0 then return nil end
    return number
end
local start_ms, end_ms, expire_ms = integer(ARGV[1]), integer(ARGV[2]), integer(ARGV[3])
local total, available, revision = integer(ARGV[4]), integer(ARGV[5]), integer(ARGV[6])
local allow_create = ARGV[7]
local merchant = ARGV[8]
if not start_ms or not end_ms or not expire_ms or not total or not available or not revision
        or start_ms >= end_ms or end_ms >= expire_ms or available > total
        or (allow_create ~= '0' and allow_create ~= '1')
        or not merchant or #merchant > 19 or not string.match(merchant, '^[1-9]%d*$')
        or not key_type(KEYS[1], 'hash') or not key_type(KEYS[2], 'hash') then
    return redis.error_reply('INVALID_COUPON_STATE')
end

local time = redis.call('TIME')
local now_ms = time[1] * 1000 + math.floor(time[2] / 1000)
if now_ms >= end_ms then return 0 end

if redis.call('EXISTS', KEYS[1]) == 0 then
    -- 活动开放后元数据丢失时保持关闭。未开放的活动可重建，因为从未有用户预扣。
    if allow_create == '0' and now_ms >= start_ms then return -1 end
    if redis.call('EXISTS', KEYS[2]) ~= 0 then return -1 end
    redis.call('HSET', KEYS[1], 'start', ARGV[1], 'end', ARGV[2], 'stock', ARGV[5],
            'total', ARGV[4], 'revision', ARGV[6], 'expire', ARGV[3], 'ready', '0', 'merchant', merchant)
    redis.call('HSET', KEYS[2], '_state', '1')
    redis.call('PEXPIREAT', KEYS[1], ARGV[3])
    redis.call('PEXPIREAT', KEYS[2], ARGV[3])
    return 1
end
if redis.call('HGET', KEYS[2], '_state') ~= '1' then return -1 end
local existing = redis.call('HMGET', KEYS[1], 'revision', 'total', 'stock')
local old_revision, old_total, old_stock = integer(existing[1]), integer(existing[2]), tonumber(existing[3])
if not old_revision or not old_total or not old_stock or old_stock % 1 ~= 0 then
    return redis.error_reply('INVALID_COUPON_STATE')
end
if revision > old_revision then
    -- 预热后的调整只加容量差，避免把尚未落库的在途预扣重新变成可领库存。
    local updated = old_stock + total - old_total
    redis.call('HSET', KEYS[1], 'stock', string.format('%.0f', updated), 'total', ARGV[4], 'revision', ARGV[6])
end
return 1

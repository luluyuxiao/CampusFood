-- Lua 运行错误不会回滚之前的写入，先校验所有键类型和会参与算术的参数。
local function key_type(key, expected)
    local actual = redis.call('TYPE', key)['ok']
    return actual == 'none' or actual == expected
end
local function id(value)
    return type(value) == 'string' and #value <= 19 and string.match(value, '^[1-9]%d*$')
end
if not id(ARGV[1]) or not id(ARGV[2])
        or not ARGV[3] or #ARGV[3] ~= 36 or not string.match(ARGV[3], '^[0-9a-f%-]+$')
        or not key_type(KEYS[1], 'hash') or not key_type(KEYS[2], 'hash')
        or not key_type(KEYS[3], 'stream') or not key_type(KEYS[4], 'string') then
    return redis.error_reply('INVALID_COUPON_CLAIM')
end
local user, activity, request = ARGV[1], ARGV[2], ARGV[3]
local known = redis.call('HGET', KEYS[2], user)
if known then
    return 'KNOWN|' .. string.sub(known, 1, 36)
end
if redis.call('HGET', KEYS[2], '_state') ~= '1' or redis.call('HGET', KEYS[1], 'ready') ~= '1' then
    return 'NOT_READY'
end
local state = redis.call('HMGET', KEYS[1], 'start', 'end', 'stock', 'expire', 'merchant')
local start_ms, end_ms, stock, expire_ms = tonumber(state[1]), tonumber(state[2]), tonumber(state[3]), tonumber(state[4])
local merchant = state[5]
if not start_ms or not end_ms or not stock or not expire_ms or stock % 1 ~= 0
        or math.abs(stock) > 2000000 or start_ms >= end_ms or end_ms >= expire_ms or expire_ms % 1 ~= 0
        or expire_ms > 9007199254740991
        or not id(merchant) then
    return redis.error_reply('INVALID_COUPON_STATE')
end
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
if now < start_ms then return 'NOT_STARTED' end
if now >= end_ms then return 'ENDED' end
if stock <= 0 then return 'SOLD_OUT' end
if redis.call('EXISTS', KEYS[4]) ~= 0 then return redis.error_reply('COUPON_REQUEST_COLLISION') end

-- Stream 先登记稳定请求号，随后预扣与标记在同一脚本内完成，其他命令观察不到中间态。
redis.call('XADD', KEYS[3], '*', 'request', request, 'user', user, 'activity', activity, 'merchant', merchant,
        'accepted', string.format('%.0f', now))
redis.call('HSET', KEYS[1], 'stock', string.format('%.0f', stock - 1))
redis.call('HSET', KEYS[2], user, request .. '|PENDING')
redis.call('SET', KEYS[4], user .. '|' .. activity, 'PXAT', string.format('%.0f', expire_ms))
return 'PENDING|' .. request

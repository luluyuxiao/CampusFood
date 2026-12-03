local outcome = ARGV[3]
if outcome ~= 'SUCCEEDED' and outcome ~= 'FAILED' then return redis.error_reply('INVALID_COUPON_OUTCOME') end
local activity_type, users_type = redis.call('TYPE', KEYS[1])['ok'], redis.call('TYPE', KEYS[2])['ok']
if activity_type == 'none' or users_type == 'none' then return 0 end
if activity_type ~= 'hash' or users_type ~= 'hash' then return redis.error_reply('INVALID_COUPON_STATE') end
local current = redis.call('HGET', KEYS[2], ARGV[1])
if current ~= ARGV[2] .. '|PENDING' then return 0 end

if outcome == 'SUCCEEDED' then
    redis.call('HSET', KEYS[2], ARGV[1], ARGV[2] .. '|SUCCEEDED')
else
    -- 只有当前暂占者仍是该请求时才能退库存。Redis 成功后、数据库记账前崩溃也不会二次补偿。
    local stock = tonumber(redis.call('HGET', KEYS[1], 'stock'))
    if not stock or stock % 1 ~= 0 or math.abs(stock) > 2000000 then
        return redis.error_reply('INVALID_COUPON_STATE')
    end
    redis.call('HSET', KEYS[1], 'stock', string.format('%.0f', stock + 1))
    redis.call('HDEL', KEYS[2], ARGV[1])
end
redis.call('DEL', KEYS[3])
return 1

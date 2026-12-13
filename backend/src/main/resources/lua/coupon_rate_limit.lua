-- 两级限流分别调用此单键脚本。按 Redis 时间保留 (millis - window, millis] 内的请求。
-- 每次放行写入独立 UUID 并刷新 TTL，被拒请求既不加计数也不续期。
local window = tonumber(ARGV[1])
local limit = tonumber(ARGV[2])
local now = redis.call('TIME')
local millis = now[1] * 1000 + math.floor(now[2] / 1000)
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', millis - window)
if redis.call('ZCARD', KEYS[1]) >= limit then return 0 end
redis.call('ZADD', KEYS[1], millis, ARGV[3])
redis.call('PEXPIRE', KEYS[1], window)
return 1

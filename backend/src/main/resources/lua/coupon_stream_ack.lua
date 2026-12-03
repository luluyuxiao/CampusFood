-- 这个 Stream 只服务一个消费者组。Confirm 后原子 XACK + XDEL，未确认条目保留等待重领。
local acknowledged = redis.call('XACK', KEYS[1], ARGV[1], ARGV[2])
if acknowledged == 1 then redis.call('XDEL', KEYS[1], ARGV[2]) end
return acknowledged

-- 返回 XAUTOCLAIM 的游标；即使本轮没有认领到条目，下一轮也能继续越过仍未过租约的条目。
local response = redis.call('XAUTOCLAIM', KEYS[1], ARGV[1], ARGV[2], ARGV[3], ARGV[4], 'COUNT', ARGV[5])
local result = {response[1]}
for _, entry in ipairs(response[2]) do
    local fields = {}
    for i = 1, #entry[2], 2 do fields[entry[2][i]] = entry[2][i + 1] end
    result[#result + 1] = entry[1]
    result[#result + 1] = fields.request or ''
    result[#result + 1] = fields.user or ''
    result[#result + 1] = fields.activity or ''
    result[#result + 1] = fields.merchant or ''
    result[#result + 1] = fields.accepted or ''
end
return result

local response = redis.pcall('XGROUP', 'CREATE', KEYS[1], ARGV[1], '0', 'MKSTREAM')
if type(response) == 'table' and response.err and not string.find(response.err, 'BUSYGROUP', 1, true) then
    return response
end
return 1

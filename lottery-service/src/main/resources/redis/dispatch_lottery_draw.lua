local existing = redis.call('GET', KEYS[1])
if existing then
    return existing
end

local streamId = redis.call('XADD', KEYS[2], '*', 'orderId', ARGV[1], 'payload', ARGV[2])
redis.call('SET', KEYS[1], streamId, 'EX', 7776000)
return streamId

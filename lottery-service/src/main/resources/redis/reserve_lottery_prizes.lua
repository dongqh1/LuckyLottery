local requestField = 'request:' .. ARGV[1]
local cached = redis.call('HGET', KEYS[1], requestField)
if cached then
    return cached
end

local count = tonumber(ARGV[2])
if not count or count < 1 or count > 10 or #ARGV ~= count * 2 + 2 then
    return redis.error_reply('invalid lottery reservation arguments')
end

local stockByPrize = {}
for i = 1, count do
    local argIndex = 3 + (i - 1) * 2
    local prizeId = tonumber(ARGV[argIndex])
    local initialStock = tonumber(ARGV[argIndex + 1])
    if not prizeId or prizeId < 0 or prizeId ~= math.floor(prizeId)
            or not initialStock or initialStock < 0 or initialStock ~= math.floor(initialStock) then
        return redis.error_reply('invalid lottery inventory snapshot')
    end
    if prizeId > 0 and stockByPrize[prizeId] == nil then
        local stock = redis.call('HGET', KEYS[1], 'stock:' .. tostring(prizeId))
        if stock then
            stock = tonumber(stock)
            if not stock or stock < 0 or stock ~= math.floor(stock) then
                return redis.error_reply('invalid lottery inventory value')
            end
            stockByPrize[prizeId] = stock
        else
            stockByPrize[prizeId] = initialStock
        end
    end
end

local result = {}
for i = 1, count do
    local argIndex = 3 + (i - 1) * 2
    local prizeId = tonumber(ARGV[argIndex])
    if prizeId > 0 and stockByPrize[prizeId] > 0 then
        stockByPrize[prizeId] = stockByPrize[prizeId] - 1
        result[i] = tostring(prizeId)
    else
        result[i] = '0'
    end
end

local updates = {}
for prizeId, remaining in pairs(stockByPrize) do
    updates[#updates + 1] = 'stock:' .. tostring(prizeId)
    updates[#updates + 1] = tostring(remaining)
end
local packed = table.concat(result, ',')
updates[#updates + 1] = requestField
updates[#updates + 1] = packed
redis.call('HSET', KEYS[1], unpack(updates))
return packed

-- 活动结束：把活动池当前可抢库存一次性清零并记录回收金额（幂等），同时把活动状态置为已结束
-- KEYS[1] 活动状态 hash；KEYS[2] 活动池库存；KEYS[3] 活动结束回收 marker（持久保存回收金额，供 DB 失败重试）
-- ARGV 无
--
-- 返回：库存数量字符串（整数）/ SYSTEM_BUSY（state/stock 缺失或库存值异常）
if redis.call('EXISTS', KEYS[3]) == 1 then
    return redis.call('GET', KEYS[3])
end

local state = redis.call('HMGET', KEYS[1], 'status', 'endAtMs')
if not state[1] or not state[2] then
    return 'SYSTEM_BUSY'
end
local stockRaw = redis.call('GET', KEYS[2])
if not stockRaw then
    return 'SYSTEM_BUSY'
end
local stock = tonumber(stockRaw)
if not stock or stock < 0 then
    return 'SYSTEM_BUSY'
end

local amountStr = string.format('%.0f', stock)
redis.call('SET', KEYS[2], '0')
redis.call('SET', KEYS[3], amountStr)
redis.call('HSET', KEYS[1], 'status', '2')
return amountStr

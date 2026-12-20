-- 管理库存调整：带 requestId 幂等 marker 的活动池库存增减
-- KEYS[1] 活动状态 hash；KEYS[2] 活动池库存；KEYS[3] 调整幂等 marker
-- ARGV[1] 带符号的 delta（整数，正=增加活动库存，负=减少活动库存）
--
-- 返回：OK|<newStock> / ALREADY（同 requestId 同 delta 已执行）/ CONFLICT（同 requestId 不同 delta）/
--       INSUFFICIENT（活动池可抢库存不足，仅减库存）/ ENDED / SYSTEM_BUSY
local delta = tonumber(ARGV[1])
if not delta or delta == 0 then
    return 'INVALID'
end

local existing = redis.call('GET', KEYS[3])
if existing then
    if tonumber(existing) == delta then
        return 'ALREADY'
    end
    return 'CONFLICT'
end

local state = redis.call('HMGET', KEYS[1], 'status', 'endAtMs')
if not state[1] or not state[2] then
    return 'SYSTEM_BUSY'
end
local redisTime = redis.call('TIME')
local nowMs = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
if tonumber(state[1]) == 2 or nowMs >= tonumber(state[2]) then
    return 'ENDED'
end

local stockRaw = redis.call('GET', KEYS[2])
if not stockRaw then
    return 'SYSTEM_BUSY'
end
local stock = tonumber(stockRaw)
if not stock then
    return 'SYSTEM_BUSY'
end
if stock + delta < 0 then
    return 'INSUFFICIENT'
end

local newStock = redis.call('INCRBY', KEYS[2], delta)
redis.call('SET', KEYS[3], ARGV[1])
return 'OK|' .. string.format('%.0f', newStock)

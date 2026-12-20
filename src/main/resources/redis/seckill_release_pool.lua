-- 活动进行中释放回活动池：幂等 +1 可抢库存 + 清理用户槽位/在途登记
-- KEYS[1] 活动状态 hash；KEYS[2] 活动池库存；KEYS[3] 用户槽位；KEYS[4] 在途 zset；KEYS[5] 释放幂等 marker；KEYS[6] 在途元数据 hash
-- ARGV[1] qualificationId；ARGV[2] orderNo（无订单的失败场景传空字符串）；ARGV[3] marker TTL 毫秒
--
-- 返回：OK（本次完成 +1）/ ALREADY（已释放过，未重复 +1）/ ENDED（活动已结束，不 +1，由 Java 侧纠正退回商品库存）/
--       SYSTEM_BUSY（state/stock 键缺失或异常，不 +1）
local function clearSlot()
    local slot = redis.call('GET', KEYS[3])
    if slot then
        if slot == ('P|' .. ARGV[1]) then
            redis.call('DEL', KEYS[3])
        elseif ARGV[2] and ARGV[2] ~= '' and slot == ('S|' .. ARGV[2]) then
            redis.call('DEL', KEYS[3])
        end
    end
    redis.call('ZREM', KEYS[4], ARGV[1])
    redis.call('HDEL', KEYS[6], ARGV[1])
end

-- 数据库台账唯一键保证“每资格只释放一次”，这里是 Redis 投影的幂等保护，避免回调重试重复 +1
if redis.call('GET', KEYS[5]) then
    clearSlot()
    return 'ALREADY'
end

local state = redis.call('HMGET', KEYS[1], 'status', 'endAtMs')
local status = state[1]
local endAtMs = state[2]
if not status or not endAtMs then
    return 'SYSTEM_BUSY'
end
if redis.call('EXISTS', KEYS[2]) == 0 then
    return 'SYSTEM_BUSY'
end

local redisTime = redis.call('TIME')
local nowMs = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
if tonumber(status) == 2 or nowMs >= tonumber(endAtMs) then
    -- 活动已经结束：池子已被结束任务回收/即将回收，不能再把库存加回活动池
    clearSlot()
    return 'ENDED'
end

redis.call('SET', KEYS[5], 'POOL', 'PX', ARGV[3])
redis.call('INCR', KEYS[2])
clearSlot()
return 'OK'

-- 秒杀资格受理：库存预扣 + 用户槽位 + 在途登记 + XADD 到 Stream，单脚本原子完成
-- KEYS[1] 活动状态 hash: status / frozen / startAtMs / endAtMs
-- KEYS[2] 活动商品可抢库存 string
-- KEYS[3] 用户槽位 string: P|<qualificationId> / S|<orderNo> / R|<orderNo>（已退款不可再买）
-- KEYS[4] 受理事件 stream
-- KEYS[5] 在途 zset: qualificationId -> acceptedAtMs
-- KEYS[6] 在途元数据 hash: qualificationId -> userId（供卡住清扫定位用户）
-- ARGV[1] qualificationId
-- ARGV[2] userId
-- ARGV[3] activityId
-- ARGV[4] productId
-- ARGV[5] addressId
-- ARGV[6] traceId（可为空字符串）
-- ARGV[7] 槽位 TTL 在活动结束后的追加毫秒数（如 86400000）
--
-- 返回：ACCEPTED|<qualId>|<acceptedAtMs> / DUPLICATE_CLICK / EXISTING_SUCCESS|<orderNo> /
--       REFUNDED|<orderNo> / SOLD_OUT / NOT_STARTED / ENDED / FROZEN / SYSTEM_BUSY

local state = redis.call('HMGET', KEYS[1], 'status', 'frozen', 'startAtMs', 'endAtMs')
local status = state[1]
local frozen = state[2]
local startAtMs = state[3]
local endAtMs = state[4]
if not status or not frozen or not startAtMs or not endAtMs then
    return 'SYSTEM_BUSY'
end

if frozen == '1' then
    return 'FROZEN'
end

-- 使用 Redis 服务器时间，避免多应用节点时钟漂移
local redisTime = redis.call('TIME')
local nowMs = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
local nowStr = string.format('%.0f', nowMs)

if nowMs < tonumber(startAtMs) then
    return 'NOT_STARTED'
end
if tonumber(status) == 2 or nowMs >= tonumber(endAtMs) then
    return 'ENDED'
end

local slot = redis.call('GET', KEYS[3])
if slot then
    if string.sub(slot, 1, 2) == 'P|' then
        return 'DUPLICATE_CLICK'
    elseif string.sub(slot, 1, 2) == 'S|' then
        return 'EXISTING_SUCCESS|' .. string.sub(slot, 3)
    elseif string.sub(slot, 1, 2) == 'R|' then
        return 'REFUNDED|' .. string.sub(slot, 3)
    else
        return 'SYSTEM_BUSY'
    end
end

local stockRaw = redis.call('GET', KEYS[2])
if not stockRaw then
    return 'SYSTEM_BUSY'
end
local stock = tonumber(stockRaw)
if not stock then
    return 'SYSTEM_BUSY'
end
if stock <= 0 then
    return 'SOLD_OUT'
end

-- 以下写入必须保持在同一脚本内，避免扣了库存没有事件 / 没有槽位
redis.call('DECR', KEYS[2])

-- 用户槽位：P|qualificationId，TTL = 活动结束 + 追加时间（默认 1 天）
redis.call('SET', KEYS[3], 'P|' .. ARGV[1])
local expireAtStr = string.format('%.0f', tonumber(endAtMs) + tonumber(ARGV[7]))
redis.call('PEXPIREAT', KEYS[3], expireAtStr)

-- 在途登记：score = Redis 受理时间；元数据 hash 保存 userId，供后续卡住清扫不扫 slot key 也能定位用户
redis.call('ZADD', KEYS[5], nowStr, ARGV[1])
redis.call('HSET', KEYS[6], ARGV[1], ARGV[2])
redis.call('PEXPIREAT', KEYS[6], expireAtStr)

-- 受理事件写入 Stream，等待中继转发 Kafka
redis.call('XADD', KEYS[4], '*',
    'qualificationId', ARGV[1],
    'userId', ARGV[2],
    'activityId', ARGV[3],
    'productId', ARGV[4],
    'acceptedAt', nowStr,
    'addressId', ARGV[5],
    'traceId', ARGV[6])

return 'ACCEPTED|' .. ARGV[1] .. '|' .. nowStr

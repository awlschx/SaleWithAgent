-- 秒杀已支付订单退款：用户槽位转成 R|orderNo，表示已退款不可再次购买；清在途登记/元数据
-- KEYS[1] 用户槽位；KEYS[2] 在途 zset；KEYS[3] 在途元数据 hash
-- ARGV[1] qualificationId；ARGV[2] orderNo
local slot = redis.call('GET', KEYS[1])
if slot == ('S|' .. ARGV[2]) or slot == ('P|' .. ARGV[1]) then
    local ttl = redis.call('PTTL', KEYS[1])
    redis.call('SET', KEYS[1], 'R|' .. ARGV[2])
    if ttl > 0 then
        redis.call('PEXPIRE', KEYS[1], ttl)
    end
end
redis.call('ZREM', KEYS[2], ARGV[1])
redis.call('HDEL', KEYS[3], ARGV[1])
return 'OK'

-- 落单成功后更新用户槽位投影：P|qualificationId -> S|orderNo，并清掉在途登记与在途元数据
-- KEYS[1] 用户槽位；KEYS[2] 在途 zset；KEYS[3] 在途元数据 hash
-- ARGV[1] qualificationId；ARGV[2] orderNo
local expected = 'P|' .. ARGV[1]
if redis.call('GET', KEYS[1]) == expected then
    local ttl = redis.call('PTTL', KEYS[1])
    redis.call('SET', KEYS[1], 'S|' .. ARGV[2])
    if ttl > 0 then
        redis.call('PEXPIRE', KEYS[1], ttl)
    end
end
redis.call('ZREM', KEYS[2], ARGV[1])
redis.call('HDEL', KEYS[3], ARGV[1])
return 'OK'

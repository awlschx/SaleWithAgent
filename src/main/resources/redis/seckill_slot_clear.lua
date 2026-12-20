-- 资格终态失败/释放：清掉属于该资格的槽位（处理中 P| 或成功 S|orderNo），并移出在途登记与元数据
-- KEYS[1] 用户槽位；KEYS[2] 在途 zset；KEYS[3] 在途元数据 hash
-- ARGV[1] qualificationId；ARGV[2] orderNo（没有订单的失败场景传空字符串）
local slot = redis.call('GET', KEYS[1])
if slot then
    if slot == ('P|' .. ARGV[1]) then
        redis.call('DEL', KEYS[1])
    elseif ARGV[2] and ARGV[2] ~= '' and slot == ('S|' .. ARGV[2]) then
        redis.call('DEL', KEYS[1])
    end
end
redis.call('ZREM', KEYS[2], ARGV[1])
redis.call('HDEL', KEYS[3], ARGV[1])
return 'OK'

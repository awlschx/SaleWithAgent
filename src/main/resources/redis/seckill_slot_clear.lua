-- 资格终态失败/释放：清掉仍属于该资格的处理中槽位，并移出在途登记
-- KEYS[1] 用户槽位；KEYS[2] 在途 zset
-- ARGV[1] qualificationId
if redis.call('GET', KEYS[1]) == ('P|' .. ARGV[1]) then
    redis.call('DEL', KEYS[1])
end
redis.call('ZREM', KEYS[2], ARGV[1])
return 'OK'

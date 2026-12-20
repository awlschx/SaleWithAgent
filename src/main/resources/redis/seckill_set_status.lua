-- 设置活动状态（0 未开始 / 1 进行中 / 2 已结束）；state 不存在时失败关闭
-- KEYS[1] 活动状态 hash；ARGV[1] status
if redis.call('EXISTS', KEYS[1]) == 0 then
    return 'SYSTEM_BUSY'
end
redis.call('HSET', KEYS[1], 'status', ARGV[1])
return 'OK'

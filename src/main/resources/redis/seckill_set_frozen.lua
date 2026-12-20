-- 设置活动冻结标记；state 不存在时失败关闭，绝不创建半截 state
-- KEYS[1] 活动状态 hash；ARGV[1] frozen（0/1）
if redis.call('EXISTS', KEYS[1]) == 0 then
    return 'SYSTEM_BUSY'
end
redis.call('HSET', KEYS[1], 'frozen', ARGV[1])
return 'OK'

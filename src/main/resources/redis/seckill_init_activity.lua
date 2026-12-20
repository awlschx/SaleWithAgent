-- 活动创建预热：原子写活动 state 与所有活动商品初始可抢库存
-- KEYS[1] 活动状态 hash；KEYS[2..n] 各活动商品 stock key
-- ARGV[1] status；ARGV[2] frozen；ARGV[3] startAtMs；ARGV[4] endAtMs；ARGV[5..] 与 KEYS[2..n] 一一对应的库存数量
if (#KEYS - 1) ~= (#ARGV - 4) then
    return 'SYSTEM_BUSY'
end
redis.call('HSET', KEYS[1],
    'status', ARGV[1],
    'frozen', ARGV[2],
    'startAtMs', ARGV[3],
    'endAtMs', ARGV[4])
for i = 2, #KEYS do
    redis.call('SET', KEYS[i], ARGV[i + 3])
end
return 'OK'

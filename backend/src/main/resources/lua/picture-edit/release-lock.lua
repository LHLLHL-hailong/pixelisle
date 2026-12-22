-- 退出编辑或断开连接时，只释放当前连接持有的锁。
local lockKey = KEYS[1]        -- 图片编辑锁
local token = ARGV[1]          -- 本次抢锁成功时生成的令牌

-- 锁已过期或已被其他连接取得，旧连接不能删除它。
local currentToken = redis.call('GET', lockKey)
if currentToken ~= token then
    return 0
end

-- 成功删除一把锁，返回 1。
return redis.call('DEL', lockKey)

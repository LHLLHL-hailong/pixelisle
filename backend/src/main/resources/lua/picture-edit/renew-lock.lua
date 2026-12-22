-- 收到心跳时，只给持锁连接续期。
local lockKey = KEYS[1]        -- 图片编辑锁
local token = ARGV[1]          -- 当前连接的令牌
local ttlSeconds = ARGV[2]     -- 续期后的剩余秒数

local currentToken = redis.call('GET', lockKey)
if currentToken ~= token then
    return 0
end

-- 重新设置过期时间，成功返回 1。
return redis.call('EXPIRE', lockKey, ttlSeconds)

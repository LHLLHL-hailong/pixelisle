-- 写入画布快照前，再确认编辑权仍属于当前连接。
local lockKey = KEYS[1]        -- 图片编辑锁
local snapshotKey = KEYS[2]    -- 同一张图片的快照
local token = ARGV[1]          -- 当前连接的令牌
local snapshot = ARGV[2]       -- Java 端已序列化的完整快照
local ttlSeconds = ARGV[3]     -- 快照保留秒数

-- 构造快照期间锁可能已经易主，旧数据不能覆盖新编辑者的画布。
local currentToken = redis.call('GET', lockKey)
if currentToken ~= token then
    return 0
end

redis.call('SET', snapshotKey, snapshot, 'EX', ttlSeconds)
return 1

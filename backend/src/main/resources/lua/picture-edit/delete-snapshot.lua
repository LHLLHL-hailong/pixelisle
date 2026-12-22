-- 图片保存完成后，只清理当前持锁者对应的画布快照。
local lockKey = KEYS[1]        -- 图片编辑锁
local snapshotKey = KEYS[2]    -- 同一张图片的快照
local token = ARGV[1]          -- 当前连接的令牌

local currentToken = redis.call('GET', lockKey)
if currentToken ~= token then
    return 0
end

-- 即使没有快照，持锁者仍可发送 SAVE_COMPLETE，因此不直接返回 DEL 的结果。
redis.call('DEL', snapshotKey)
return 1

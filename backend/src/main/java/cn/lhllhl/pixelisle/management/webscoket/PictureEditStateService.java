package cn.lhllhl.pixelisle.management.webscoket;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditRequestMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 图片编辑状态服务 —— Redis 持久化（阶段6：服务端画布快照）
 */
@Slf4j
@Service
public class PictureEditStateService {

    private static final String KEY_PREFIX_SNAP = "ws:snap:";
    private static final String KEY_PREFIX_LOCK = "ws:lock:";
    private static final int SNAPSHOT_TTL_SECONDS = 3600;
    private static final int LOCK_TTL_SECONDS = 300;

    private static final RedisScript<Long> RELEASE_LOCK = loadScript("release-lock.lua");
    private static final RedisScript<Long> RENEW_LOCK = loadScript("renew-lock.lua");
    private static final RedisScript<Long> WRITE_SNAPSHOT = loadScript("write-snapshot.lua");
    private static final RedisScript<Long> DELETE_SNAPSHOT = loadScript("delete-snapshot.lua");

    private static RedisScript<Long> loadScript(String filename) {
        return RedisScript.of(new ClassPathResource("lua/picture-edit/" + filename), Long.class);
    }

    @Resource
    private RedisTemplate<String, Object> redisTemplate;

    // ═══════════ 画布快照 ═══════════

    /**
     * 根据编辑消息更新服务端画布快照。同 key 覆盖写，天然替代压缩。
     */
    public boolean updateSnapshotIfOwner(Long pictureId, String token, PictureEditRequestMessage req) {
        if (token == null) return false;
        String snapshotKey = KEY_PREFIX_SNAP + pictureId;
        Object existing = redisTemplate.opsForValue().get(snapshotKey);
        JSONObject snap = existing != null ? JSONUtil.parseObj(existing.toString()) : newSnapshot();
        String targetId = req.getTargetId();
        String objectJSON = req.getObjectJSON();
        switch (req.getType()) {
            case "OBJECT_ADDED":
                addObject(snap, targetId, objectJSON);
                break;
            case "OBJECT_MODIFIED":
                if ("APPLY_FILTER".equals(req.getEditAction())) {
                    applyFilter(snap, targetId, objectJSON);
                } else {
                    updateObject(snap, targetId, objectJSON);
                }
                break;
            case "OBJECT_REMOVED":
                removeObject(snap, targetId);
                break;
            case "CROP_CHANGE":
                updateCrop(snap, req.getCropParams());
                break;
            default:
                return false;
        }
        // 构造快照时锁可能已过期，写回时必须仍持有本次授权。
        Long result = redisTemplate.execute(
                WRITE_SNAPSHOT,
                Arrays.asList(KEY_PREFIX_LOCK + pictureId, snapshotKey),
                token,
                snap.toString(),
                SNAPSHOT_TTL_SECONDS
        );
        return Long.valueOf(1).equals(result);
    }

    /**
     * 获取完整快照（新用户同步用）
     */
    public String getSnapshotForSync(Long pictureId) {
        try {
            String key = KEY_PREFIX_SNAP + pictureId;
            Object val = redisTemplate.opsForValue().get(key);
            return val != null ? val.toString() : null;
        } catch (Exception e) {
            log.error("[Snapshot] getSnapshotForSync failed for picture {}", pictureId, e);
            return null;
        }
    }

    /**
     * 删除快照（保存图片后清空，新图片重新开始）
     */
    public boolean deleteSnapshotIfOwner(Long pictureId, String token) {
        if (token == null) return false;
        Long result = redisTemplate.execute(
                DELETE_SNAPSHOT,
                Arrays.asList(KEY_PREFIX_LOCK + pictureId, KEY_PREFIX_SNAP + pictureId),
                token
        );
        return Long.valueOf(1).equals(result);
    }

    // ── 快照字段更新 ──

    /** 新建空快照 */
    private JSONObject newSnapshot() {
        JSONObject snap = new JSONObject();
        snap.set("objects", new JSONArray());
        snap.set("crop", null);
        snap.set("filter", null);
        return snap;
    }

    /** OBJECT_ADDED：追加对象到数组末尾 */
    private void addObject(JSONObject snap, String targetId, String objectJSON) {
        if (targetId == null || objectJSON == null) return;
        JSONArray objects = snap.getJSONArray("objects");
        JSONObject entry = new JSONObject();
        entry.set("id", targetId);
        entry.set("data", JSONUtil.parseObj(objectJSON));
        objects.add(entry);
    }

    /** OBJECT_MODIFIED：同 id 替换 data */
    private void updateObject(JSONObject snap, String targetId, String objectJSON) {
        if (targetId == null || objectJSON == null) return;
        JSONArray objects = snap.getJSONArray("objects");
        for (int i = 0; i < objects.size(); i++) {
            JSONObject entry = objects.getJSONObject(i);
            if (targetId.equals(entry.getStr("id"))) {
                entry.set("data", JSONUtil.parseObj(objectJSON));
                return;
            }
        }
        // 没找到 → 当作新增（理论上不会走到这里，但兜底）
        log.warn("[Snapshot] OBJECT_MODIFIED for unknown targetId={}, adding as new", targetId);
        addObject(snap, targetId, objectJSON);
    }

    /** OBJECT_REMOVED：从数组中删除 */
    private void removeObject(JSONObject snap, String targetId) {
        if (targetId == null) return;
        JSONArray objects = snap.getJSONArray("objects");
        for (int i = 0; i < objects.size(); i++) {
            if (targetId.equals(objects.getJSONObject(i).getStr("id"))) {
                objects.remove(i);
                return;
            }
        }
    }

    /** 应用滤镜 */
    private void applyFilter(JSONObject snap, String targetId, String objectJSON) {
        if (objectJSON != null) {
            JSONObject data = JSONUtil.parseObj(objectJSON);
            snap.set("filter", data.getStr("filter"));
        }
    }

    /** 更新剪切框 */
    private void updateCrop(JSONObject snap, Map<String, Object> cropParams) {
        if (cropParams != null) {
            snap.set("crop", cropParams);
        }
    }

    // ═══════════ 编辑锁 ═══════════

    /** 每次成功获取都产生新令牌，同账号的其他连接也不能使用这把锁。 */
    public String acquireLock(Long pictureId, Long userId) {
        String token = userId + ":" + UUID.randomUUID();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                KEY_PREFIX_LOCK + pictureId, token, LOCK_TTL_SECONDS, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(acquired) ? token : null;
    }

    public boolean releaseLock(Long pictureId, String token) {
        if (token == null) return false;
        Long result = redisTemplate.execute(
                RELEASE_LOCK,
                Collections.singletonList(KEY_PREFIX_LOCK + pictureId),
                token
        );
        return Long.valueOf(1).equals(result);
    }

    public boolean isLockOwner(Long pictureId, String token) {
        return token != null && token.equals(redisTemplate.opsForValue().get(KEY_PREFIX_LOCK + pictureId));
    }

    public boolean heartbeat(Long pictureId, String token) {
        if (token == null) return false;
        Long result = redisTemplate.execute(
                RENEW_LOCK,
                Collections.singletonList(KEY_PREFIX_LOCK + pictureId),
                token,
                LOCK_TTL_SECONDS
        );
        return Long.valueOf(1).equals(result);
    }
}

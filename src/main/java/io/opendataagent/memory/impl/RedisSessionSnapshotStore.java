package io.opendataagent.memory.impl;

import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import io.opendataagent.memory.SessionSnapshotStore;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Redis 短期会话记忆：最新语义快照（String）。
 * <p>
 * 键与序列化约定：值一律 fastjson2 JSON 字符串；
 * 快照 {@code open-data-agent:memory:snapshot:{sessionId}}，TTL = {@code memory.session-ttl}。
 * <p>
 * 读取失败返回 null（等价失忆，不阻断查询主流程）；写入失败仅 log.warn。
 */
@Slf4j
@Component
public class RedisSessionSnapshotStore implements SessionSnapshotStore {

    /** 快照键前缀 */
    public static final String KEY_SNAPSHOT_PREFIX = "open-data-agent:memory:snapshot:";

    private final StringRedisTemplate redisTemplate;
    private final MemoryProperties memoryProperties;

    /**
     * @param redisTemplate    Redis 模板（String/String）
     * @param memoryProperties 会话记忆配置（session-ttl）
     */
    public RedisSessionSnapshotStore(
            StringRedisTemplate redisTemplate,
            MemoryProperties memoryProperties) {
        this.redisTemplate = redisTemplate;
        this.memoryProperties = memoryProperties;
    }

    @Override
    public SemanticSessionSnapshot get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue()
                    .get(KEY_SNAPSHOT_PREFIX + sessionId.trim());
            if (json == null || json.isBlank()) {
                return null;
            }
            return JSON.parseObject(json, SemanticSessionSnapshot.class);
        } catch (Exception e) {
            log.warn("[MemoryStore] 读取快照失败，降级为无记忆: sessionId={}, error={}",
                    sessionId, e.getMessage());
            return null;
        }
    }

    @Override
    public void putSnapshot(String sessionId, SemanticSessionSnapshot snapshot) {
        if (sessionId == null || sessionId.isBlank() || snapshot == null) {
            return;
        }
        String sid = sessionId.trim();
        try {
            redisTemplate.opsForValue()
                    .set(KEY_SNAPSHOT_PREFIX + sid, JSON.toJSONString(snapshot), resolveTtl());
            log.info("[MemoryStore] 快照写入 Redis sessionId={}, question={}",
                    sid, snapshot.getQuestion());
        } catch (Exception e) {
            log.warn("[MemoryStore] 快照写入 Redis 失败: sessionId={}, error={}",
                    sid, e.getMessage());
        }
    }

    /**
     * 会话 TTL；配置缺失或非法时兜底 24h。
     */
    private Duration resolveTtl() {
        Duration ttl = memoryProperties.getSessionTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return Duration.ofHours(24);
        }
        return ttl;
    }
}

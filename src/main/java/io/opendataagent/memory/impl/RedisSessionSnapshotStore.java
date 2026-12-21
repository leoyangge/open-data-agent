package io.opendataagent.memory.impl;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Redis 短期会话记忆：有界语义快照栈（默认保留最近 3 轮）。
 * <p>
 * 键与序列化约定：
 * <ul>
 *   <li>键名：{@code open-data-agent:memory:snapshot:{sessionId}}，TTL = {@code memory.session-ttl}；</li>
 *   <li>值：fastjson2 JSON 数组（按时间从早到晚排列），同时向下兼容旧版单对象 JSON 反序列化；</li>
 *   <li>同轮合并：若新快照与栈顶具有相同的 {@code effectiveQuestion} 与 {@code dsl}，原地合并替换栈顶
 *       （避免 {@code rememberSnapshotOnly} + {@code rememberTurn} 在同一轮内重复占两个槽位）。</li>
 * </ul>
 * 读取失败返回 null / 空列表（等价失忆，不阻断主流程）；写入失败仅 log.warn。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "data-agent.memory.store", havingValue = "redis")
public class RedisSessionSnapshotStore implements SessionSnapshotStore {

    /** 快照键前缀 */
    public static final String KEY_SNAPSHOT_PREFIX = "open-data-agent:memory:snapshot:";

    private final StringRedisTemplate redisTemplate;
    private final MemoryProperties memoryProperties;

    public RedisSessionSnapshotStore(
            StringRedisTemplate redisTemplate,
            MemoryProperties memoryProperties) {
        this.redisTemplate = redisTemplate;
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
    }

    @Override
    public SemanticSessionSnapshot get(String sessionId) {
        List<SemanticSessionSnapshot> history = getHistory(sessionId);
        return history.isEmpty() ? null : history.get(history.size() - 1);
    }

    @Override
    public List<SemanticSessionSnapshot> getHistory(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        try {
            String json = redisTemplate.opsForValue()
                    .get(KEY_SNAPSHOT_PREFIX + sessionId.trim());
            return parseSnapshotList(json);
        } catch (Exception e) {
            log.warn("[MemoryStore] 读取快照栈失败，降级为无记忆: sessionId={}, error={}",
                    sessionId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public void putSnapshot(String sessionId, SemanticSessionSnapshot snapshot) {
        if (sessionId == null || sessionId.isBlank() || snapshot == null) {
            return;
        }
        String sid = sessionId.trim();
        try {
            List<SemanticSessionSnapshot> history = new ArrayList<>(getHistory(sid));
            if (!history.isEmpty() && isSameTurn(history.get(history.size() - 1), snapshot)) {
                history.set(history.size() - 1, snapshot);
            } else {
                history.add(snapshot);
            }
            int maxTurns = resolveMaxTurns();
            if (history.size() > maxTurns) {
                history = new ArrayList<>(history.subList(history.size() - maxTurns, history.size()));
            }
            redisTemplate.opsForValue()
                    .set(KEY_SNAPSHOT_PREFIX + sid, JSON.toJSONString(history), resolveTtl());
            log.info("[MemoryStore] 快照栈写入 Redis sessionId={}, size={}, question={}",
                    sid, history.size(), snapshot.getQuestion());
        } catch (Exception e) {
            log.warn("[MemoryStore] 快照栈写入 Redis 失败: sessionId={}, error={}",
                    sid, e.getMessage());
        }
    }

    @Override
    public void delete(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sid = sessionId.trim();
        try {
            redisTemplate.delete(KEY_SNAPSHOT_PREFIX + sid);
            log.info("[MemoryStore] 已清除会话快照栈 sessionId={}", sid);
        } catch (Exception e) {
            log.warn("[MemoryStore] 清除会话快照栈失败: sessionId={}, error={}", sid, e.getMessage());
        }
    }

    static List<SemanticSessionSnapshot> parseSnapshotList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        String trimmed = json.trim();
        if (trimmed.startsWith("[")) {
            List<SemanticSessionSnapshot> list = JSON.parseArray(trimmed, SemanticSessionSnapshot.class);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            List<SemanticSessionSnapshot> clean = new ArrayList<>(list.size());
            for (SemanticSessionSnapshot item : list) {
                if (item != null) {
                    clean.add(item);
                }
            }
            return clean;
        }
        // Backward compatibility with legacy single-object snapshot
        SemanticSessionSnapshot single = JSON.parseObject(trimmed, SemanticSessionSnapshot.class);
        return single == null ? List.of() : List.of(single);
    }

    private static boolean isSameTurn(SemanticSessionSnapshot existing, SemanticSessionSnapshot incoming) {
        if (existing == null || incoming == null) {
            return false;
        }
        String existingEff = existing.getEffectiveQuestion() != null
                ? existing.getEffectiveQuestion().trim() : existing.getQuestion();
        String incomingEff = incoming.getEffectiveQuestion() != null
                ? incoming.getEffectiveQuestion().trim() : incoming.getQuestion();
        if (!Objects.equals(existingEff, incomingEff)) {
            return false;
        }
        String existingDsl = existing.getDsl() == null ? null : JSON.toJSONString(existing.getDsl());
        String incomingDsl = incoming.getDsl() == null ? null : JSON.toJSONString(incoming.getDsl());
        return Objects.equals(existingDsl, incomingDsl);
    }

    private int resolveMaxTurns() {
        int max = memoryProperties.getSnapshotMaxTurns();
        return max > 0 ? max : 3;
    }

    private Duration resolveTtl() {
        Duration ttl = memoryProperties.getSessionTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return Duration.ofHours(24);
        }
        return ttl;
    }
}

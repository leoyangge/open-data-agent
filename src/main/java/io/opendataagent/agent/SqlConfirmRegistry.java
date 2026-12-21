package io.opendataagent.agent;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.config.DataAgentConfirmProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SQL HITL 挂起表：按 confirmId 登记 / 完成 / 超时清理，支持会话级作废与跨节点 Redis Pub/Sub 审批协同。
 * <p>
 * 键为 confirmId（工具调用 ID），同会话可并存多笔挂起；
 * confirmId 缺失时退化为会话单槽（旧客户端兼容）。
 * SSE 断开或异常时调用 {@link #invalidateSession} 按拒绝结束该会话全部挂起，
 * 避免断开后的确认在无人接收结果的流上盲执行。
 * <p>
 * 多实例部署时，若注入了 Redis 且开启 {@code data-agent.distributed.redis-sync-enabled=true}：
 * <ul>
 *   <li>挂起节点在登记时将待审批元信息写入带 TTL 的 Redis Key（{@code data-agent:hitl:pending:<confirmId>}）；</li>
 *   <li>任意节点收到 {@code /api/v1/chat/confirm} 时，若本机未命中则检查 Redis 元信息并通过 Pub/Sub 频道
 *       {@code data-agent:hitl:decision} 广播审批决策；</li>
 *   <li>持有挂起 {@link PendingSqlConfirm} 的节点收到消息后立即唤醒本地 {@code CompletableFuture}；</li>
 *   <li>未配置 Redis 或 Redis 异常时完全退回本机内存模式，保证优雅降级。</li>
 * </ul>
 */
@Slf4j
@Component
public class SqlConfirmRegistry {

    public static final String HITL_DECISION_CHANNEL = "data-agent:hitl:decision";
    public static final String HITL_PENDING_KEY_PREFIX = "data-agent:hitl:pending:";
    public static final String HITL_SESSION_KEY_PREFIX = "data-agent:hitl:session:";

    private final DataAgentConfirmProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final boolean redisSyncEnabled;
    private final RedisMessageListenerContainer listenerContainer;
    private final Map<String, PendingSqlConfirm> pending = new ConcurrentHashMap<>();

    /**
     * Local-only constructor (for unit tests or deployments without Redis).
     *
     * @param properties 确认超时配置
     */
    public SqlConfirmRegistry(DataAgentConfirmProperties properties) {
        this(properties, null, null, false);
    }

    @Autowired
    public SqlConfirmRegistry(
            DataAgentConfirmProperties properties,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) RedisConnectionFactory redisConnectionFactory,
            @Value("${data-agent.distributed.redis-sync-enabled:false}") boolean redisSyncEnabled) {
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.redisSyncEnabled = redisSyncEnabled && redisTemplate != null;
        this.listenerContainer = initListenerContainer(redisConnectionFactory, this.redisSyncEnabled);
    }

    private RedisMessageListenerContainer initListenerContainer(
            RedisConnectionFactory connectionFactory, boolean enabled) {
        if (!enabled || connectionFactory == null) {
            return null;
        }
        try {
            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connectionFactory);
            container.addMessageListener(
                    (message, pattern) -> {
                        if (message != null && message.getBody() != null) {
                            onRedisDecisionMessage(new String(message.getBody(), StandardCharsets.UTF_8));
                        }
                    },
                    new ChannelTopic(HITL_DECISION_CHANNEL));
            container.afterPropertiesSet();
            container.start();
            log.info("[HITL-Sync] Subscribed to Redis Pub/Sub channel {}", HITL_DECISION_CHANNEL);
            return container;
        } catch (Exception e) {
            log.warn("[HITL-Sync] Failed to subscribe to Redis channel {}; falling back to local-only mode: {}",
                    HITL_DECISION_CHANNEL, e.getMessage());
            return null;
        }
    }

    @PreDestroy
    public void destroy() {
        if (listenerContainer != null) {
            try {
                listenerContainer.stop();
                listenerContainer.destroy();
            } catch (Exception e) {
                log.debug("[HITL-Sync] Error stopping Redis listener container: {}", e.getMessage());
            }
        }
    }

    /**
     * 用户确认等待超时毫秒。
     */
    public long getTimeoutMs() {
        return properties.getTimeoutMs();
    }

    /**
     * 登记一次挂起（同键覆盖旧挂起并按拒绝完成）。
     *
     * @param confirm 挂起快照
     */
    public void put(PendingSqlConfirm confirm) {
        if (confirm == null || confirm.getSessionId() == null) {
            return;
        }
        cleanupExpired();
        String key = keyOf(confirm);
        PendingSqlConfirm old = pending.put(key, confirm);
        if (old != null && !old.getDecision().isDone()) {
            old.getDecision().complete(false);
            log.warn("[HITL] 覆盖挂起 confirmId={}", key);
        }
        storePendingMetaInRedis(key, confirm);
    }

    /**
     * 按 confirmId 取挂起。
     *
     * @param confirmId 确认 ID
     * @return 挂起或 null
     */
    public PendingSqlConfirm get(String confirmId) {
        cleanupExpired();
        if (confirmId == null) {
            return null;
        }
        return pending.get(confirmId);
    }

    /**
     * 按 confirmId 移除挂起。
     *
     * @param confirmId 确认 ID
     * @return 被移除的挂起，可能为 null
     */
    public PendingSqlConfirm remove(String confirmId) {
        if (confirmId == null) {
            return null;
        }
        PendingSqlConfirm removed = pending.remove(confirmId);
        deletePendingMetaFromRedis(confirmId, removed != null ? removed.getSessionId() : null);
        return removed;
    }

    /**
     * 按 confirmId 完成用户决策（支持跨节点 Redis Pub/Sub 转发）。
     *
     * @param confirmId 确认 ID
     * @param approved  是否批准
     * @return 是否找到未完成挂起
     */
    public boolean completeByConfirmId(String confirmId, boolean approved) {
        cleanupExpired();
        if (confirmId == null || confirmId.isBlank()) {
            return false;
        }
        String trimmed = confirmId.trim();
        PendingSqlConfirm confirm = pending.get(trimmed);
        if (confirm != null) {
            boolean completed = complete(confirm, approved);
            if (completed) {
                deletePendingMetaFromRedis(trimmed, confirm.getSessionId());
            }
            return completed;
        }
        return publishDecisionIfPendingInRedis(trimmed, null, approved);
    }

    /**
     * 按会话完成最新一笔挂起（无 confirmId 的旧客户端兼容路径，支持跨节点 Redis Pub/Sub 转发）。
     *
     * @param sessionId 会话 ID
     * @param approved  是否批准
     * @return 是否找到未完成挂起
     */
    public boolean completeBySession(String sessionId, boolean approved) {
        cleanupExpired();
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String trimmed = sessionId.trim();
        PendingSqlConfirm newest = pending.values().stream()
                .filter(p -> trimmed.equals(p.getSessionId()))
                .max(Comparator.comparingLong(PendingSqlConfirm::getCreatedAtMs))
                .orElse(null);
        if (newest != null) {
            boolean completed = complete(newest, approved);
            if (completed) {
                deletePendingMetaFromRedis(keyOf(newest), trimmed);
            }
            return completed;
        }
        return publishSessionDecisionInRedis(trimmed, approved);
    }

    /**
     * 会话级作废：按拒绝完成并移除该会话全部挂起，返回作废笔数。
     *
     * @param sessionId 会话 ID
     * @param reason    作废原因（日志与调用方记录用）
     * @return 作废的挂起笔数
     */
    public int invalidateSession(String sessionId, String reason) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, PendingSqlConfirm> e : pending.entrySet()) {
            if (sessionId.equals(e.getValue().getSessionId())) {
                keys.add(e.getKey());
            }
        }
        int count = 0;
        for (String key : keys) {
            PendingSqlConfirm removed = pending.remove(key);
            if (removed == null) {
                continue;
            }
            if (!removed.getDecision().isDone()) {
                removed.getDecision().complete(false);
                log.warn("[HITL] 作废挂起 confirmId={}, reason={}", key, reason);
            }
            deletePendingMetaFromRedis(key, sessionId);
            count++;
        }
        return count;
    }

    /**
     * Handles an incoming cross-node HITL decision message from Redis Pub/Sub.
     * Package-visible / public to allow deterministic unit testing without a live Redis server.
     */
    public void onRedisDecisionMessage(String messageBody) {
        if (messageBody == null || messageBody.isBlank()) {
            return;
        }
        try {
            JSONObject obj = JSON.parseObject(messageBody);
            if (obj == null || !obj.containsKey("approved")) {
                return;
            }
            boolean approved = obj.getBooleanValue("approved");
            String confirmId = obj.getString("confirmId");
            String sessionId = obj.getString("sessionId");
            if (confirmId != null && !confirmId.isBlank()) {
                PendingSqlConfirm local = pending.get(confirmId.trim());
                if (local != null && complete(local, approved)) {
                    log.info("[HITL-Sync] Applied remote decision via Redis Pub/Sub confirmId={}, approved={}",
                            confirmId, approved);
                    return;
                }
            }
            if (sessionId != null && !sessionId.isBlank()) {
                PendingSqlConfirm newest = pending.values().stream()
                        .filter(p -> sessionId.trim().equals(p.getSessionId()))
                        .max(Comparator.comparingLong(PendingSqlConfirm::getCreatedAtMs))
                        .orElse(null);
                if (newest != null && complete(newest, approved)) {
                    log.info("[HITL-Sync] Applied remote session decision via Redis Pub/Sub sessionId={}, approved={}",
                            sessionId, approved);
                }
            }
        } catch (Exception e) {
            log.warn("[HITL-Sync] Ignoring malformed Redis HITL decision payload: {}", e.getMessage());
        }
    }

    private void storePendingMetaInRedis(String key, PendingSqlConfirm confirm) {
        if (!redisSyncEnabled) {
            return;
        }
        try {
            Duration ttl = Duration.ofMillis(Math.max(getTimeoutMs(), 1_000L));
            JSONObject meta = new JSONObject();
            meta.put("confirmId", key);
            meta.put("sessionId", confirm.getSessionId());
            if (confirm.getPlan() != null) {
                meta.put("planId", confirm.getPlan().getPlanId());
            }
            meta.put("createdAtMs", confirm.getCreatedAtMs());
            redisTemplate.opsForValue().set(HITL_PENDING_KEY_PREFIX + key, meta.toJSONString(), ttl);
            redisTemplate.opsForValue().set(HITL_SESSION_KEY_PREFIX + confirm.getSessionId(), key, ttl);
        } catch (Exception e) {
            log.warn("[HITL-Sync] Failed to store pending metadata in Redis (degraded to local): {}", e.getMessage());
        }
    }

    private void deletePendingMetaFromRedis(String confirmId, String sessionId) {
        if (!redisSyncEnabled) {
            return;
        }
        try {
            if (confirmId != null && !confirmId.isBlank()) {
                redisTemplate.delete(HITL_PENDING_KEY_PREFIX + confirmId);
            }
            if (sessionId != null && !sessionId.isBlank()) {
                String sessionKey = HITL_SESSION_KEY_PREFIX + sessionId;
                if (confirmId == null || confirmId.isBlank()) {
                    redisTemplate.delete(sessionKey);
                } else {
                    String current = redisTemplate.opsForValue().get(sessionKey);
                    if (current == null || confirmId.equals(current.trim())) {
                        redisTemplate.delete(sessionKey);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[HITL-Sync] Failed to delete pending metadata in Redis: {}", e.getMessage());
        }
    }

    private boolean publishDecisionIfPendingInRedis(String confirmId, String sessionId, boolean approved) {
        if (!redisSyncEnabled) {
            return false;
        }
        try {
            String pendingKey = HITL_PENDING_KEY_PREFIX + confirmId;
            if (!Boolean.TRUE.equals(redisTemplate.hasKey(pendingKey))) {
                return false;
            }
            JSONObject msg = new JSONObject();
            msg.put("confirmId", confirmId);
            if (sessionId != null) {
                msg.put("sessionId", sessionId);
            }
            msg.put("approved", approved);
            redisTemplate.convertAndSend(HITL_DECISION_CHANNEL, msg.toJSONString());
            redisTemplate.delete(pendingKey);
            if (sessionId != null) {
                redisTemplate.delete(HITL_SESSION_KEY_PREFIX + sessionId);
            }
            log.info("[HITL-Sync] Published cross-node HITL decision to {} confirmId={}, approved={}",
                    HITL_DECISION_CHANNEL, confirmId, approved);
            return true;
        } catch (Exception e) {
            log.warn("[HITL-Sync] Redis cross-node HITL publish failed: {}", e.getMessage());
            return false;
        }
    }

    private boolean publishSessionDecisionInRedis(String sessionId, boolean approved) {
        if (!redisSyncEnabled) {
            return false;
        }
        try {
            String confirmId = redisTemplate.opsForValue().get(HITL_SESSION_KEY_PREFIX + sessionId);
            if (confirmId == null || confirmId.isBlank()) {
                return false;
            }
            return publishDecisionIfPendingInRedis(confirmId.trim(), sessionId, approved);
        } catch (Exception e) {
            log.warn("[HITL-Sync] Redis cross-node session lookup failed: {}", e.getMessage());
            return false;
        }
    }

    private boolean complete(PendingSqlConfirm confirm, boolean approved) {
        if (confirm == null || confirm.getDecision().isDone()) {
            return false;
        }
        return confirm.getDecision().complete(approved);
    }

    private String keyOf(PendingSqlConfirm confirm) {
        if (confirm.getConfirmId() != null && !confirm.getConfirmId().isBlank()) {
            return confirm.getConfirmId();
        }
        return "session:" + confirm.getSessionId();
    }

    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        long timeoutMs = getTimeoutMs();
        pending.entrySet().removeIf(e -> {
            if (now - e.getValue().getCreatedAtMs() <= timeoutMs) {
                return false;
            }
            if (!e.getValue().getDecision().isDone()) {
                e.getValue().getDecision().complete(false);
                log.warn("[HITL] 确认超时 confirmId={}", e.getKey());
            }
            deletePendingMetaFromRedis(e.getKey(), e.getValue().getSessionId());
            return true;
        });
    }
}

package io.opendataagent.memory;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记忆后台任务轻量分布式防重锁：
 * <ul>
 *   <li>优先使用 Redis {@code SET key token NX EX} + Lua 原子比对释放，防止多副本同时压缩同一会话或画像重复烧 Token；</li>
 *   <li>Redis 不可用时自动降级为进程内 {@link ConcurrentHashMap} 互斥集，绝不阻塞也不占用数据库连接池。</li>
 * </ul>
 */
@Slf4j
@Component
public class MemoryJobLock {

    public static final String KEY_LOCK_PREFIX = "open-data-agent:memory:lock:";

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final Set<String> localLocks = ConcurrentHashMap.newKeySet();

    public MemoryJobLock() {
        this(null);
    }

    @Autowired
    public MemoryJobLock(@Autowired(required = false) StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 尝试加锁并执行任务；若锁已被其他节点或线程持有则跳过并返回 {@code false}。
     */
    public boolean executeWithLock(String lockName, Duration ttl, Runnable task) {
        if (lockName == null || lockName.isBlank() || task == null) {
            return false;
        }
        String key = KEY_LOCK_PREFIX + lockName.trim();
        Duration safeTtl = (ttl == null || ttl.isZero() || ttl.isNegative())
                ? Duration.ofMinutes(3) : ttl;

        if (redisTemplate != null) {
            String token = UUID.randomUUID().toString();
            try {
                Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, safeTtl);
                if (!Boolean.TRUE.equals(acquired)) {
                    log.debug("[MemoryLock] 分布式锁已被占用，跳过: key={}", key);
                    return false;
                }
                try {
                    task.run();
                } finally {
                    releaseRedisLock(key, token);
                }
                return true;
            } catch (Exception e) {
                log.debug("[MemoryLock] Redis 锁不可用，降级为进程内互斥锁: key={}, reason={}",
                        key, e.getMessage());
            }
        }

        if (!localLocks.add(key)) {
            log.debug("[MemoryLock] 本地互斥锁已被占用，跳过: key={}", key);
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            localLocks.remove(key);
        }
    }

    private void releaseRedisLock(String key, String token) {
        try {
            redisTemplate.execute(UNLOCK_SCRIPT, List.of(key), token);
        } catch (Exception e) {
            log.debug("[MemoryLock] 释放 Redis 锁失败（将随 TTL 自动过期）: key={}, reason={}",
                    key, e.getMessage());
        }
    }
}

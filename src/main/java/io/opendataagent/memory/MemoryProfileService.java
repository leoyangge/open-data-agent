package io.opendataagent.memory;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.mapper.memory.MemoryUserProfileMapper;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import io.opendataagent.model.entity.memory.MemoryUserProfile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 用户长期记忆读取服务：长期记忆（画像 + 会话压缩摘要）读写一律 PG（短期才走 Redis）。
 * <p>
 * 消费端：
 * <ol>
 *   <li>{@link QueryContextRewriter}：追问消歧改写时注入用户画像；</li>
 *   <li>{@link io.opendataagent.service.impl.DataAgentServiceImpl}：Host 启动时按业务域隔离注入用户画像 +
 *       「最近 1 条 + 语义最相关 Top-K」混合召回的历史会话摘要（无 Embedding 服务时自动降级为最近 N 条）。</li>
 * </ol>
 * 无记录或存储异常一律静默降级返回 null / 空串，绝不阻断主流程。
 */
@Slf4j
@Component
public class MemoryProfileService {

    private static final long MEMORY_CACHE_TTL_MS = 30_000L;
    private static final int MEMORY_CACHE_MAX_SIZE = 512;
    private static final ExecutorService IO_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final MemoryUserProfileMapper profileMapper;
    private final MemorySessionSummaryMapper summaryMapper;
    private final MemoryProperties memoryProperties;
    private final EmbeddingClient embeddingClient;

    private final Map<String, CachedEntry<String>> profileCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedEntry<String>> eldest) {
                    return size() > MEMORY_CACHE_MAX_SIZE;
                }
            });
    private final Map<String, CachedEntry<List<MemorySessionSummary>>> recentSummaryCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedEntry<List<MemorySessionSummary>>> eldest) {
                    return size() > MEMORY_CACHE_MAX_SIZE;
                }
            });

    public MemoryProfileService(MemoryUserProfileMapper profileMapper) {
        this(profileMapper, null, new MemoryProperties(), null);
    }

    public MemoryProfileService(
            MemoryUserProfileMapper profileMapper,
            MemorySessionSummaryMapper summaryMapper,
            MemoryProperties memoryProperties) {
        this(profileMapper, summaryMapper, memoryProperties, null);
    }

    @Autowired
    public MemoryProfileService(
            MemoryUserProfileMapper profileMapper,
            MemorySessionSummaryMapper summaryMapper,
            MemoryProperties memoryProperties,
            @Autowired(required = false) EmbeddingClient embeddingClient) {
        this.profileMapper = profileMapper;
        this.summaryMapper = summaryMapper;
        this.memoryProperties = memoryProperties != null ? memoryProperties : new MemoryProperties();
        this.embeddingClient = embeddingClient;
    }

    public void evictUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String uid = userId.trim();
        profileCache.remove(uid);
        String prefix = uid + "|";
        synchronized (recentSummaryCache) {
            recentSummaryCache.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    public String getProfile(String userId) {
        if (userId == null || userId.isBlank() || profileMapper == null) {
            return null;
        }
        String uid = userId.trim();
        long now = System.currentTimeMillis();
        CachedEntry<String> cached = profileCache.get(uid);
        if (cached != null && cached.expireAtMs > now) {
            return cached.value;
        }
        try {
            MemoryUserProfile profile = profileMapper.selectById(uid);
            String val = (profile == null || profile.getProfileJson() == null)
                    ? null : profile.getProfileJson();
            profileCache.put(uid, new CachedEntry<>(val, now + MEMORY_CACHE_TTL_MS));
            return val;
        } catch (Exception e) {
            log.warn("[MemoryProfile] 画像读取 PG 失败: userId={}, error={}",
                    userId, e.getMessage());
            return null;
        }
    }

    public List<MemorySessionSummary> getRecentSummaries(String userId, int limit) {
        return getRecentSummaries(userId, null, limit);
    }

    public List<MemorySessionSummary> getRecentSummaries(String userId, String domainCode, int limit) {
        if (userId == null || userId.isBlank() || summaryMapper == null || limit <= 0) {
            return List.of();
        }
        String uid = userId.trim();
        String resolvedDomain = resolveDomain(domainCode);
        String cacheKey = uid + "|" + resolvedDomain + "|" + limit;
        long now = System.currentTimeMillis();
        CachedEntry<List<MemorySessionSummary>> cached = recentSummaryCache.get(cacheKey);
        if (cached != null && cached.expireAtMs > now) {
            return cached.value;
        }
        try {
            List<MemorySessionSummary> list = summaryMapper.selectRecentByUserAndDomain(
                    uid, resolvedDomain, limit);
            List<MemorySessionSummary> safe = (list == null || list.isEmpty()) ? List.of() : List.copyOf(list);
            recentSummaryCache.put(cacheKey, new CachedEntry<>(safe, now + MEMORY_CACHE_TTL_MS));
            return safe;
        } catch (Exception e) {
            log.warn("[MemoryProfile] 近期会话摘要读取 PG 失败: userId={}, domain={}, error={}",
                    userId, resolvedDomain, e.getMessage());
            return List.of();
        }
    }

    /**
     * 混合召回历史会话摘要：按 user_id + domain_code 隔离，
     * Embedding 可用时取「最近 1 条 + 语义最相关 Top-K（去重）」；不可用时平滑退化为「最近 N 条」。
     */
    public List<MemorySessionSummary> recallSummaries(
            String userId, String domainCode, String currentQuestion) {
        int totalBudget = memoryProperties.getLongterm().getSummary().getInjectRecentCount();
        if (userId == null || userId.isBlank() || summaryMapper == null || totalBudget <= 0) {
            return List.of();
        }
        String resolvedDomain = resolveDomain(domainCode);
        List<MemorySessionSummary> recent = getRecentSummaries(userId, resolvedDomain, totalBudget);
        if (recent.size() <= 1 || embeddingClient == null || embeddingClient.isDisabled()
                || currentQuestion == null || currentQuestion.isBlank()) {
            return recent;
        }

        int semanticBudget = memoryProperties.getLongterm().getSummary().getInjectSemanticCount();
        if (semanticBudget <= 0) {
            return recent;
        }

        List<MemorySessionSummary> semantic = List.of();
        try {
            float[] vec = embeddingClient.embed(currentQuestion.trim());
            String vectorLiteral = EmbeddingClient.toVectorStr(vec);
            List<MemorySessionSummary> hits = summaryMapper.selectSemanticByUserAndDomain(
                    userId.trim(), resolvedDomain, vectorLiteral, semanticBudget + 1);
            if (hits != null) {
                semantic = hits;
            }
        } catch (Exception e) {
            log.debug("[MemoryProfile] 摘要语义召回降级为时间倒序: userId={}, domain={}, reason={}",
                    userId, resolvedDomain, e.getMessage());
            return recent;
        }

        if (semantic.isEmpty()) {
            return recent;
        }

        // Keep #1 most recent summary + up to semanticBudget semantically closest summaries, fill remainder from recent
        Map<String, MemorySessionSummary> merged = new LinkedHashMap<>();
        putIfValid(merged, recent.get(0));
        int semanticAdded = 0;
        for (MemorySessionSummary s : semantic) {
            if (merged.size() >= totalBudget || semanticAdded >= semanticBudget) {
                break;
            }
            if (putIfValid(merged, s)) {
                semanticAdded++;
            }
        }
        for (int i = 1; i < recent.size() && merged.size() < totalBudget; i++) {
            putIfValid(merged, recent.get(i));
        }
        return new ArrayList<>(merged.values());
    }

    public String buildHostLongTermMemoryContext(String userId) {
        return buildHostLongTermMemoryContext(userId, null, null);
    }

    /**
     * 组装注入 Open Data Agent 系统提示词尾部的跨会话长期记忆段落（用户画像 + 业务域隔离混合召回摘要）。
     */
    public String buildHostLongTermMemoryContext(
            String userId, String domainCode, String currentQuestion) {
        if (userId == null || userId.isBlank()) {
            return "";
        }
        CompletableFuture<String> profileFuture = CompletableFuture.supplyAsync(
                () -> getProfile(userId), IO_EXECUTOR);
        CompletableFuture<List<MemorySessionSummary>> summaryFuture = CompletableFuture.supplyAsync(
                () -> recallSummaries(userId, domainCode, currentQuestion), IO_EXECUTOR);
        String profileJson = profileFuture.join();
        List<MemorySessionSummary> summaries = summaryFuture.join();

        boolean hasProfile = profileJson != null && !profileJson.isBlank();
        StringBuilder sumBuf = new StringBuilder();
        if (!summaries.isEmpty()) {
            int maxSummaryChars = memoryProperties.getLongterm().getSummary().getInjectMaxChars();
            for (MemorySessionSummary s : summaries) {
                if (s == null || s.getSummary() == null || s.getSummary().isBlank()) {
                    continue;
                }
                String line = "  * " + s.getSummary().trim() + "\n";
                if (maxSummaryChars > 0 && sumBuf.length() + line.length() > maxSummaryChars) {
                    int remain = maxSummaryChars - sumBuf.length();
                    if (remain > 4) {
                        sumBuf.append(line, 0, remain);
                    }
                    break;
                }
                sumBuf.append(line);
            }
        }
        boolean hasSummaries = !sumBuf.isEmpty();
        if (!hasProfile && !hasSummaries) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## 用户长期记忆（跨会话背景，仅供参考指代与偏好；数据问题仍必须调用 call_sql_agent 实时查询）\n");
        if (hasProfile) {
            int maxProfileChars = memoryProperties.getLongterm().getProfile().getMaxChars();
            String truncatedProfile = (maxProfileChars > 0 && profileJson.length() > maxProfileChars)
                    ? profileJson.substring(0, maxProfileChars)
                    : profileJson;
            sb.append("- 用户画像: ").append(truncatedProfile).append("\n");
        }
        if (hasSummaries) {
            sb.append("- 相关历史会话摘要:\n").append(sumBuf);
        }
        return sb.toString();
    }

    private static boolean putIfValid(Map<String, MemorySessionSummary> target, MemorySessionSummary item) {
        if (item == null || item.getSessionId() == null || item.getSessionId().isBlank()) {
            return false;
        }
        if (target.containsKey(item.getSessionId())) {
            return false;
        }
        target.put(item.getSessionId(), item);
        return true;
    }

    private static String resolveDomain(String domainCode) {
        return (domainCode == null || domainCode.isBlank()) ? "default" : domainCode.trim();
    }

    private record CachedEntry<T>(T value, long expireAtMs) {
    }
}

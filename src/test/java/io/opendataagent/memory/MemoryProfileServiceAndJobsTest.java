package io.opendataagent.memory;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.mapper.memory.MemoryUserProfileMapper;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MemoryProfileServiceAndJobsTest {

    @Mock
    private MemoryUserProfileMapper profileMapper;

    @Mock
    private MemorySessionSummaryMapper summaryMapper;

    @Mock
    private MemorySessionArchiveMapper archiveMapper;

    @Mock
    private EmbeddingClient embeddingClient;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    @Test
    void hybridRecallCombinesMostRecentAndSemanticallyClosestWithinSameDomain() {
        MemoryProperties props = new MemoryProperties();
        MemoryProfileService service = new MemoryProfileService(
                profileMapper, summaryMapper, props, embeddingClient);

        MemorySessionSummary sLatest = summary("s-latest", "manufacturing", "最近排查焊装车间产量趋势");
        MemorySessionSummary sOldYield = summary("s-old-yield", "manufacturing", "分析冲压车间良品率波动");
        MemorySessionSummary sOldFault = summary("s-old-fault", "manufacturing", "排查冲压设备故障与停机原因");

        when(summaryMapper.selectRecentByUserAndDomain("u1", "manufacturing", 3))
                .thenReturn(List.of(sLatest, sOldYield));
        when(embeddingClient.embed("设备为什么停机"))
                .thenReturn(new float[]{0.1f, 0.2f});
        when(summaryMapper.selectSemanticByUserAndDomain(eq("u1"), eq("manufacturing"), eq("[0.1,0.2]"), eq(3)))
                .thenReturn(List.of(sOldFault, sLatest, sOldYield));

        List<MemorySessionSummary> recalled = service.recallSummaries("u1", "manufacturing", "设备为什么停机");
        assertEquals(3, recalled.size());
        assertEquals("s-latest", recalled.get(0).getSessionId());
        assertEquals("s-old-fault", recalled.get(1).getSessionId());
        assertEquals("s-old-yield", recalled.get(2).getSessionId());
    }

    @Test
    void hybridRecallDegradesGracefullyWhenEmbeddingUnavailable() {
        MemoryProperties props = new MemoryProperties();
        MemoryProfileService service = new MemoryProfileService(
                profileMapper, summaryMapper, props, embeddingClient);

        MemorySessionSummary s1 = summary("s1", "manufacturing", "关注产量");
        MemorySessionSummary s2 = summary("s2", "manufacturing", "关注良品率");
        when(summaryMapper.selectRecentByUserAndDomain("u1", "manufacturing", 3))
                .thenReturn(List.of(s1, s2));
        when(embeddingClient.embed(anyString())).thenThrow(new RuntimeException("connection refused"));

        List<MemorySessionSummary> recalled = service.recallSummaries("u1", "manufacturing", "查停机");
        assertEquals(2, recalled.size());
        assertEquals("s1", recalled.get(0).getSessionId());
        assertEquals("s2", recalled.get(1).getSessionId());
    }

    @Test
    void jobLockSkipsWhenRedisLockHeldByAnotherReplicaAndFallsBackLocallyOnRedisError() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

        MemoryJobLock lock = new MemoryJobLock(redisTemplate);
        AtomicInteger runs = new AtomicInteger();
        boolean acquired = lock.executeWithLock("summary:s1", Duration.ofMinutes(2), runs::incrementAndGet);
        assertFalse(acquired);
        assertEquals(0, runs.get());

        // When Redis throws, falls back to local lock and still runs once
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        boolean fallbackAcquired = lock.executeWithLock("summary:s1", Duration.ofMinutes(2), runs::incrementAndGet);
        assertTrue(fallbackAcquired);
        assertEquals(1, runs.get());
    }

    @Test
    void summaryJobEnforcesNoSensitiveNumbersPromptPersistsDomainEmbeddingAndCleansExpiredArchives() {
        String prompt = MemorySummaryJob.buildSummaryPrompt(null, "1. 问: 查总产量 答: 总产量3796");
        assertTrue(prompt.contains("安全红线"));
        assertTrue(prompt.contains("严禁写入具体业务数值"));

        MemoryProperties props = new MemoryProperties();
        MemorySummaryJob job = new MemorySummaryJob(
                archiveMapper, summaryMapper, null, props, new MemoryJobLock(), embeddingClient) {
            @Override
            protected String callFastLlmSummary(String previousSummary, String turnsText) {
                return "关注各车间总产量与已完工产量趋势对比";
            }
        };

        MemorySessionArchive turn = new MemorySessionArchive();
        turn.setSessionId("s-mfg");
        turn.setUserId("u1");
        turn.setDomainCode("manufacturing");
        turn.setQuestion("按天对比总产量和已完工产量");
        turn.setCreatedAt(OffsetDateTime.now());

        when(summaryMapper.selectBySessionId("s-mfg")).thenReturn(null);
        when(archiveMapper.selectBySessionIdAfter("s-mfg", null)).thenReturn(List.of(turn));
        when(embeddingClient.embed("关注各车间总产量与已完工产量趋势对比")).thenReturn(new float[]{0.5f, 0.5f});

        job.summarizeOne(Map.of("sessionId", "s-mfg", "userId", "u1", "domainCode", "manufacturing"), 1);

        ArgumentCaptor<MemorySessionSummary> captor = ArgumentCaptor.forClass(MemorySessionSummary.class);
        verify(summaryMapper).upsert(captor.capture());
        assertEquals("manufacturing", captor.getValue().getDomainCode());
        verify(summaryMapper).updateEmbedding("s-mfg", "[0.5,0.5]");

        when(archiveMapper.deleteExpiredSummarized(90)).thenReturn(12);
        job.cleanupExpiredArchives();
        verify(archiveMapper).deleteExpiredSummarized(90);
    }

    private static MemorySessionSummary summary(String sid, String domain, String text) {
        MemorySessionSummary s = new MemorySessionSummary();
        s.setSessionId(sid);
        s.setUserId("u1");
        s.setDomainCode(domain);
        s.setSummary(text);
        return s;
    }
}

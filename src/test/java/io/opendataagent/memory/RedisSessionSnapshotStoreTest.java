package io.opendataagent.memory;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.memory.impl.RedisSessionSnapshotStore;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisSessionSnapshotStoreTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private final Map<String, String> backingMap = new HashMap<>();
    private RedisSessionSnapshotStore store;

    @BeforeEach
    void setUp() {
        MemoryProperties props = new MemoryProperties();
        props.setSnapshotMaxTurns(3);
        store = new RedisSessionSnapshotStore(redisTemplate, props);

        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(valueOps.get(anyString())).thenAnswer(inv -> backingMap.get(inv.getArgument(0)));
        lenient().doAnswer(inv -> {
            backingMap.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        lenient().when(redisTemplate.delete(anyString())).thenAnswer(inv -> {
            backingMap.remove(inv.getArgument(0));
            return true;
        });
    }

    @Test
    void maintainsBoundedThreeTurnStackAndMergesSameTurnWrites() {
        // Turn 1: rememberSnapshotOnly followed by rememberTurn with final answer -> should occupy only 1 slot
        store.putSnapshot("s1", snap("按车间查总产量", "按车间查总产量", "total_output", null));
        store.putSnapshot("s1", snap("按车间查总产量", "按车间查总产量", "total_output", "冲压车间最高"));
        assertEquals(1, store.getHistory("s1").size());
        assertEquals("冲压车间最高", store.get("s1").getAnswer());

        // Turn 2, 3, 4 -> evicts turn 1, retains turns 2, 3, 4
        store.putSnapshot("s1", snap("只看冲压车间", "冲压车间总产量", "total_output", "ok2"));
        store.putSnapshot("s1", snap("换成良品率", "冲压车间良品率", "yield_rate", "ok3"));
        store.putSnapshot("s1", snap("那焊装车间呢", "焊装车间良品率", "yield_rate", "ok4"));

        List<SemanticSessionSnapshot> history = store.getHistory("s1");
        assertEquals(3, history.size());
        assertEquals("冲压车间总产量", history.get(0).getEffectiveQuestion());
        assertEquals("冲压车间良品率", history.get(1).getEffectiveQuestion());
        assertEquals("焊装车间良品率", history.get(2).getEffectiveQuestion());
        assertEquals("焊装车间良品率", store.get("s1").getEffectiveQuestion());

        store.delete("s1");
        assertNull(store.get("s1"));
        assertEquals(0, store.getHistory("s1").size());
    }

    @Test
    void deserializesLegacySingleSnapshotObjectGracefully() {
        SemanticSessionSnapshot legacy = snap("总产量是多少", "总产量是多少", "total_output", "3796");
        backingMap.put(RedisSessionSnapshotStore.KEY_SNAPSHOT_PREFIX + "legacy-s", JSON.toJSONString(legacy));

        List<SemanticSessionSnapshot> history = store.getHistory("legacy-s");
        assertEquals(1, history.size());
        assertNotNull(store.get("legacy-s"));
        assertEquals("total_output", store.get("legacy-s").getDsl().getMetric());
    }

    private static SemanticSessionSnapshot snap(String raw, String eff, String metric, String answer) {
        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setEntity("work_order");
        dsl.setMetric(metric);
        return SemanticSessionSnapshot.builder()
                .question(raw)
                .effectiveQuestion(eff)
                .dsl(dsl)
                .answer(answer)
                .turnType("SQL")
                .build();
    }
}

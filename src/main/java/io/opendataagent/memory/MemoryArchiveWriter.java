package io.opendataagent.memory;

import com.alibaba.fastjson2.JSON;
import io.opendataagent.config.MemoryProperties;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * 会话流水写穿器：每轮对话结束时异步把问句、业务域、语义 DSL、截断回答结论与轮次类型落 PG，
 * 作为长期记忆（摘要/画像）的压缩原料。
 * <p>
 * 走 {@code memoryArchiveExecutor} 线程池，失败仅 log.warn，绝不阻塞查询主流程。
 */
@Slf4j
@Component
public class MemoryArchiveWriter {

    private final MemorySessionArchiveMapper archiveMapper;
    private final MemoryProperties memoryProperties;

    public MemoryArchiveWriter(
            MemorySessionArchiveMapper archiveMapper,
            MemoryProperties memoryProperties) {
        this.archiveMapper = archiveMapper;
        this.memoryProperties = memoryProperties;
    }

    @Async("memoryArchiveExecutor")
    public void writeAsync(
            String sessionId, String userId,
            String rawQuestion, String effectiveQuestion,
            SemanticQueryDSL dsl, String answer, String turnType) {
        writeAsync(sessionId, userId, "default", rawQuestion, effectiveQuestion, dsl, answer, turnType);
    }

    @Async("memoryArchiveExecutor")
    public void writeAsync(
            String sessionId, String userId, String domainCode,
            String rawQuestion, String effectiveQuestion,
            SemanticQueryDSL dsl, String answer, String turnType) {
        if (!memoryProperties.getLongterm().isArchiveEnabled()) {
            return;
        }
        try {
            MemorySessionArchive archive = new MemorySessionArchive();
            archive.setSessionId(sessionId);
            archive.setUserId(userId);
            archive.setDomainCode((domainCode == null || domainCode.isBlank()) ? "default" : domainCode.trim());
            archive.setQuestion(rawQuestion);
            archive.setEffectiveQuestion(effectiveQuestion);
            archive.setDslJson(dsl == null ? null : JSON.toJSONString(dsl));
            archive.setAnswer(answer);
            archive.setTurnType((turnType == null || turnType.isBlank()) ? "SQL" : turnType);
            archiveMapper.insert(archive);
            log.debug("[MemoryArchive] 流水落库 sessionId={}, domain={}, turnType={}, question={}",
                    sessionId, archive.getDomainCode(), archive.getTurnType(), rawQuestion);
        } catch (Exception e) {
            log.warn("[MemoryArchive] 流水写穿失败: sessionId={}, error={}",
                    sessionId, e.getMessage());
        }
    }
}

package io.opendataagent.semantic.feedback;

import io.opendataagent.config.EmbeddingClient;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.mapper.dsl.DslBadCaseMapper;
import io.opendataagent.mapper.dsl.DslGoldenCaseMapper;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.entity.dsl.DslBadCase;
import io.opendataagent.model.entity.dsl.DslGoldenCase;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BadCaseServiceTest {

    @Mock
    private DslBadCaseMapper badCaseMapper;
    @Mock
    private DslGoldenCaseMapper goldenCaseMapper;
    @Mock
    private SemanticDslValidator validator;
    @Mock
    private EmbeddingClient embeddingClient;

    @Test
    void blocksPromotingInvalidCorrectedDslToPreventGoldenCasePollution() {
        DslBadCase bad = new DslBadCase();
        bad.setId(10L);
        bad.setQuestion("总产量是多少？");
        bad.setIntent("METRIC_QUERY");
        when(badCaseMapper.selectById(10L)).thenReturn(bad);
        when(validator.validate(any(), eq(IntentResult.IntentType.METRIC_QUERY)))
                .thenReturn(new SemanticDslValidator.ValidationResult(false, List.of("指标不存在: fake_metric")));

        BadCaseService service = new BadCaseService(badCaseMapper, goldenCaseMapper, validator, embeddingClient);

        DataAgentException ex = assertThrows(DataAgentException.class, () ->
                service.promoteToGoldenCase(10L, "{\"metric\":\"fake_metric\"}", "METRIC_QUERY", null, "leo"));
        assertTrue(ex.getMessage().contains("禁止入库 Golden Case"));
        verify(goldenCaseMapper, never()).insertCase(any());
        verify(badCaseMapper, never()).updateReviewStatus(any());
    }

    @Test
    void promotesValidatedBadCaseToGoldenCaseEvenWhenEmbeddingOffline() {
        DslBadCase bad = new DslBadCase();
        bad.setId(11L);
        bad.setQuestion("总产量是多少？");
        bad.setIntent("METRIC_QUERY");
        when(badCaseMapper.selectById(11L)).thenReturn(bad);
        when(validator.validate(any(), eq(IntentResult.IntentType.METRIC_QUERY)))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));

        BadCaseService service = new BadCaseService(badCaseMapper, goldenCaseMapper, validator, embeddingClient);

        DslGoldenCase promoted = service.promoteToGoldenCase(
                11L,
                "{\"metric\":\"total_output\",\"entity\":\"work_order\"}",
                "METRIC_QUERY",
                "人工修正标准口径",
                "leo");

        assertEquals("PROMOTED_BAD_CASE", promoted.getSource());
        assertEquals("总产量是多少？", promoted.getQuestion());
        assertEquals("人工修正标准口径", promoted.getDescription());
        assertEquals("leo", promoted.getCreator());
        assertEquals("leo", promoted.getLastEditor());
        assertEquals(promoted.getCreatedDt(), promoted.getLastEditedDt());
        assertEquals(DslBadCase.STATUS_PROMOTED, bad.getStatus());
        verify(goldenCaseMapper).insertCase(any(DslGoldenCase.class));
        verify(badCaseMapper).updateReviewStatus(bad);
    }

    @Test
    void createGoldenCaseDefaultsBlankDescriptionToQuestionAndInitializesAuditFields() {
        when(validator.validate(any(), eq(IntentResult.IntentType.DIMENSION_ANALYSIS)))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));

        BadCaseService service = new BadCaseService(badCaseMapper, goldenCaseMapper, validator, embeddingClient);

        DslGoldenCase created = service.createGoldenCase(
                null,
                "最近30天各车间OEE是多少？",
                null,
                "{\"metrics\":[\"oee\"],\"entity\":\"work_order\",\"dimensions\":[\"workshop_name\"]}",
                "   ",
                "web-ui");

        assertEquals("MANUAL", created.getSource());
        assertEquals("最近30天各车间OEE是多少？", created.getDescription());
        assertEquals("web-ui", created.getCreator());
        assertEquals("web-ui", created.getLastEditor());
        assertTrue(created.getCreatedDt() != null && created.getCreatedDt() > 0);
        assertEquals(created.getCreatedDt(), created.getLastEditedDt());
        verify(goldenCaseMapper).insertCase(created);
    }
}

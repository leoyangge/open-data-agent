package io.opendataagent.semantic.validator;

import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.SemanticFilter;
import io.opendataagent.model.dto.dsl.SemanticHaving;
import io.opendataagent.model.dto.dsl.SemanticOrderBy;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslAttribute;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SemanticDslValidatorTest {

    @Mock
    private IDslMetaDataService metaDataService;

    private SemanticDslValidator validator;

    @BeforeEach
    void setUp() {
        validator = new SemanticDslValidator(metaDataService);
    }

    @Test
    void rejectsNonQueryableDimension() {
        DslMetric metric = new DslMetric();
        metric.setMetricCode("avg_score");
        metric.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(metric);

        DslDimension dim = new DslDimension();
        dim.setDimensionCode("secret_col");
        dim.setIsQueryable(false);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(dim));

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setDimensions(List.of("secret_col"));

        var result = validator.validate(dsl, IntentResult.IntentType.DIMENSION_ANALYSIS);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("不允许用于分组查询")));
    }

    @Test
    void enforcesRequiredMetricDimensions() {
        DslMetric metric = new DslMetric();
        metric.setMetricCode("avg_score");
        metric.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(metric);

        DslMetricDimension req = new DslMetricDimension();
        req.setMetricCode("avg_score");
        req.setDimensionCode("exam_term");
        req.setIsRequired(true);
        when(metaDataService.getMetricDimensionsByMetricCode("avg_score"))
                .thenReturn(List.of(req));

        SemanticQueryDSL missing = new SemanticQueryDSL();
        missing.setMetric("avg_score");
        missing.setEntity("score");

        var fail = validator.validate(missing, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(fail.valid());
        assertTrue(fail.errors().stream().anyMatch(e -> e.contains("缺少必选维度")));

        DslDimension termDim = new DslDimension();
        termDim.setDimensionCode("exam_term");
        termDim.setIsQueryable(true);
        when(metaDataService.getDimensionByCode("exam_term")).thenReturn(termDim);
        when(metaDataService.getDimensionValuesByCodes(List.of("exam_term"))).thenReturn(List.of());

        SemanticFilter f = new SemanticFilter();
        f.setDimension("exam_term");
        f.setValue("2026-spring");
        missing.setFilters(List.of(f));

        var ok = validator.validate(missing, IntentResult.IntentType.METRIC_QUERY);
        assertTrue(ok.valid());
    }

    @Test
    void allowsFreeValueWhenNoEnumConfiguredAndValidatesEnumWhenConfigured() {
        DslMetric metric = new DslMetric();
        metric.setMetricCode("avg_score");
        metric.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(metric);

        DslDimension stuName = new DslDimension();
        stuName.setDimensionCode("student_name");
        when(metaDataService.getDimensionByCode("student_name")).thenReturn(stuName);
        when(metaDataService.getDimensionValuesByCodes(List.of("student_name"))).thenReturn(List.of());

        DslDimension subject = new DslDimension();
        subject.setDimensionCode("subject");
        when(metaDataService.getDimensionByCode("subject")).thenReturn(subject);

        DslDimensionValue math = new DslDimensionValue();
        math.setDimensionCode("subject");
        math.setValueCode("MATH");
        math.setValueName("数学");
        math.setPhysicalValue("数学");
        when(metaDataService.getDimensionValuesByCodes(List.of("subject"))).thenReturn(List.of(math));

        SemanticFilter freeFilter = new SemanticFilter();
        freeFilter.setDimension("student_name");
        freeFilter.setValue("张三");

        SemanticFilter badEnum = new SemanticFilter();
        badEnum.setDimension("subject");
        badEnum.setValue("UNKNOWN");

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("avg_score");
        dsl.setEntity("score");
        dsl.setFilters(List.of(freeFilter, badEnum));

        var result = validator.validate(dsl, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().noneMatch(e -> e.contains("student_name")));
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("subject")));
    }

    @Test
    void validatesExtendedDslFieldsAndOperators() {
        DslMetric avgScore = new DslMetric();
        avgScore.setMetricCode("avg_score");
        avgScore.setEntityCode("score");
        DslMetric maxScore = new DslMetric();
        maxScore.setMetricCode("max_score");
        maxScore.setEntityCode("score");
        when(metaDataService.getMetricByCode("avg_score")).thenReturn(avgScore);
        when(metaDataService.getMetricByCode("max_score")).thenReturn(maxScore);

        DslDimension grade = new DslDimension();
        grade.setDimensionCode("grade");
        grade.setIsQueryable(true);
        when(metaDataService.getAllDimensions()).thenReturn(List.of(grade));

        DslAttribute scoreAttr = new DslAttribute();
        scoreAttr.setEntityCode("score");
        scoreAttr.setAttributeCode("score_value");
        scoreAttr.setIsQueryable(true);
        when(metaDataService.getAttributesByEntityCode("score")).thenReturn(List.of(scoreAttr));

        SemanticFilter attrFilter = new SemanticFilter();
        attrFilter.setAttribute("score_value");
        attrFilter.setOperator("BETWEEN");
        attrFilter.setValues(List.of("60", "90"));

        SemanticHaving having = new SemanticHaving();
        having.setMetric("avg_score");
        having.setOperator("GT");
        having.setValue("80");

        SemanticOrderBy orderBy = new SemanticOrderBy();
        orderBy.setField("max_score");
        orderBy.setDirection("DESC");

        SemanticQueryDSL validDsl = new SemanticQueryDSL();
        validDsl.setMetrics(List.of("avg_score", "max_score"));
        validDsl.setEntity("score");
        validDsl.setDimensions(List.of("grade"));
        validDsl.setFilters(List.of(attrFilter));
        validDsl.setHaving(List.of(having));
        validDsl.setOrderBy(List.of(orderBy));
        validDsl.setLimit(10);

        assertTrue(validator.validate(validDsl, IntentResult.IntentType.DIMENSION_ANALYSIS).valid());

        SemanticFilter badBetween = new SemanticFilter();
        badBetween.setAttribute("score_value");
        badBetween.setOperator("BETWEEN");
        badBetween.setValues(List.of("60"));

        SemanticHaving badHaving = new SemanticHaving();
        badHaving.setMetric("avg_score");
        badHaving.setOperator("GT");
        badHaving.setValue("abc");

        SemanticOrderBy badOrder = new SemanticOrderBy();
        badOrder.setField("unknown_col");
        badOrder.setDirection("SIDEWAYS");

        SemanticQueryDSL badDsl = new SemanticQueryDSL();
        badDsl.setMetrics(List.of("avg_score"));
        badDsl.setEntity("score");
        badDsl.setFilters(List.of(badBetween));
        badDsl.setHaving(List.of(badHaving));
        badDsl.setOrderBy(List.of(badOrder));
        badDsl.setLimit(0);

        var invalid = validator.validate(badDsl, IntentResult.IntentType.METRIC_QUERY);
        assertFalse(invalid.valid());
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("BETWEEN")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("HAVING")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("排序方向")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("排序字段不存在")));
        assertTrue(invalid.errors().stream().anyMatch(e -> e.contains("limit")));
    }
}

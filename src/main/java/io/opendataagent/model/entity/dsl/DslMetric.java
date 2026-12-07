package io.opendataagent.model.entity.dsl;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * DSL业务指标定义表，用于描述自然语言中的业务指标、计算逻辑以及语义向量
 */
@Data
@TableName("dsl_metric")
public class DslMetric {
    private Integer id;
    private String metricCode;
    private String metricName;
    private String metricType;
    private String entityCode;
    private String aggregationType;
    private String expression;
    /** Optional metric-scoped PostgreSQL FILTER (WHERE ...) predicate (e.g. work_orders.status = 'COMPLETED') */
    private String filterExpression;
    /** Optional comma-separated dependent entity codes for cross-table metric expressions */
    private String dependentEntities;
    private String unit;
    private Integer precisionValue;
    private String resultType;
    /** Metric polarity for root-cause analysis: POSITIVE (higher is better), NEGATIVE (lower is better), NEUTRAL */
    private String polarity;
    /** Optional numerator aggregate expression for exact RATIO root-cause decomposition */
    private String numeratorExpression;
    /** Optional denominator aggregate expression for exact RATIO root-cause decomposition */
    private String denominatorExpression;
    private String description;
    private Boolean isDeleted;
    private String creator;
    private Long createdDt;
    private String lastEditor;
    private Long lastEditedDt;

    public String resolvedPolarity() {
        if (polarity == null || polarity.isBlank()) {
            return "POSITIVE";
        }
        return polarity.trim().toUpperCase(java.util.Locale.ROOT);
    }
}

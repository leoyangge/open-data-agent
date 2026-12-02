package io.opendataagent.model.dto.dsl;

import lombok.Data;

/**
 * 语义查询聚合后过滤条件（HAVING）。
 */
@Data
public class SemanticHaving {
    private String metric;
    private String operator;
    private String value;
}

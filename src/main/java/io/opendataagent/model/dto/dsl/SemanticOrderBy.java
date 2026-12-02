package io.opendataagent.model.dto.dsl;

import lombok.Data;

/**
 * 语义查询排序项。
 */
@Data
public class SemanticOrderBy {
    private String field;
    private String direction;
}

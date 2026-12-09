package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.util.List;
import java.util.Locale;
import java.util.Set;

@Data
public class SemanticFilter {

    public static final Set<String> VALID_OPERATORS = Set.of(
            "EQ", "NE", "GT", "GTE", "LT", "LTE",
            "IN", "NOT_IN", "BETWEEN", "LIKE",
            "IS_NULL", "IS_NOT_NULL"
    );

    public static final Set<String> VALID_LOGICS = Set.of("AND", "OR");

    private String dimension;
    private String attribute;
    private String operator;
    private String value;
    private List<String> values;
    /** Logical combinator for composite filter groups: AND | OR (defaults to AND) */
    private String logic;
    /** Nested child filters for composite AND/OR condition groups */
    private List<SemanticFilter> children;

    public boolean isGroup() {
        return children != null && !children.isEmpty();
    }

    public String resolvedLogic() {
        if (logic == null || logic.isBlank()) {
            return "AND";
        }
        return logic.trim().toUpperCase(Locale.ROOT);
    }

    public String resolvedOperator() {
        if (operator == null || operator.isBlank()) {
            return "EQ";
        }
        return operator.trim().toUpperCase(Locale.ROOT);
    }

    public String resolveTargetCode() {
        if (dimension != null && !dimension.isBlank()) {
            return dimension.trim();
        }
        if (attribute != null && !attribute.isBlank()) {
            return attribute.trim();
        }
        return null;
    }

    public boolean isAttributeFilter() {
        return (dimension == null || dimension.isBlank())
                && attribute != null && !attribute.isBlank();
    }
}

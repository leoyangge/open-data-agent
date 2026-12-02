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

    private String dimension;
    private String attribute;
    private String operator;
    private String value;
    private List<String> values;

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

package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.util.Locale;
import java.util.Set;

/**
 * Deterministic analytical comparison modifier (PostgreSQL CTE + Window Function):
 * <ul>
 *   <li>{@code MOM}: period-over-period change (环比) via {@code LAG()} on timeDimension or shifted previous-period CTE on timeRange</li>
 *   <li>{@code YOY}: year-over-year change (同比) via {@code LAG(offset)} on timeDimension or -1 year CTE on timeRange</li>
 *   <li>{@code SHARE}: percentage share of total (占比) via {@code SUM(...) OVER (...)}</li>
 * </ul>
 */
@Data
public class SemanticComparison {

    public static final Set<String> SUPPORTED_TYPES = Set.of("MOM", "YOY", "SHARE");

    /** MOM | YOY | SHARE */
    private String type;

    /** Optional target metric code; defaults to the first selected metric */
    private String targetMetric;

    public String normalizedType() {
        return type == null ? null : type.trim().toUpperCase(Locale.ROOT);
    }
}

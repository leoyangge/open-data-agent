package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.util.Locale;
import java.util.Set;

/**
 * Semantic time bucketing dimension for trend queries (DAY / WEEK / MONTH / QUARTER / YEAR).
 */
@Data
public class SemanticTimeDimension {

    public static final Set<String> VALID_GRANULARITIES = Set.of(
            "DAY", "WEEK", "MONTH", "QUARTER", "YEAR"
    );

    /** Date/timestamp attribute or dimension code (supports optional entity.attribute format) */
    private String field;

    /** Time bucket granularity: DAY | WEEK | MONTH | QUARTER | YEAR */
    private String granularity;

    /** Optional output column alias (defaults to time_bucket) */
    private String alias;

    public String resolvedGranularity() {
        if (granularity == null || granularity.isBlank()) {
            return null;
        }
        return granularity.trim().toUpperCase(Locale.ROOT);
    }

    public String resolvedAlias() {
        if (alias != null && !alias.isBlank()) {
            return alias.trim();
        }
        return "time_bucket";
    }
}

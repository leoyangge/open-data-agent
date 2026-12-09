package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Window ranking specification for grouped Top-N queries (e.g. Top 3 per region/workshop).
 */
@Data
public class SemanticWindowRank {

    public static final Set<String> SUPPORTED_RANK_FUNCTIONS = Set.of(
            "ROW_NUMBER", "RANK", "DENSE_RANK"
    );

    /** Partition dimension/attribute codes (optional; empty means global ranking) */
    private List<String> partitionBy;

    /** Ranking order-by clauses (required) */
    private List<SemanticOrderBy> orderBy;

    /** Keep rows with rank <= topN (required, > 0) */
    private Integer topN;

    /** ROW_NUMBER | RANK | DENSE_RANK (defaults to ROW_NUMBER) */
    private String rankFunction;

    /** Output alias for rank column (defaults to "rn") */
    private String rankAlias;

    public String resolvedRankFunction() {
        if (rankFunction == null || rankFunction.isBlank()) {
            return "ROW_NUMBER";
        }
        return rankFunction.trim().toUpperCase(Locale.ROOT);
    }

    public String resolvedRankAlias() {
        if (rankAlias == null || rankAlias.isBlank()) {
            return "rn";
        }
        return rankAlias.trim();
    }
}

package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Data
public class SemanticQueryDSL {
    private String metric;
    private List<String> metrics;
    private String entity;
    private List<String> dimensions;
    private SemanticTimeDimension timeDimension;
    private SemanticTimeRange timeRange;
    private SemanticComparison comparison;
    private List<String> attributes;
    private List<SemanticFilter> filters;
    /** Optional list of named business filter codes from dsl_filter (filter_scope = NAMED) */
    private List<String> presetFilters;
    private List<SemanticHaving> having;
    private List<SemanticOrderBy> orderBy;
    private Integer limit;
    private Integer offset;
    private SemanticWindowRank windowRank;
    private Boolean fillMissingBuckets;

    /**
     * 合并 {@code metric} 与 {@code metrics}，去重并保持声明顺序。
     *
     * @return 非空指标编码列表
     */
    public List<String> resolveMetrics() {
        Set<String> merged = new LinkedHashSet<>();
        if (metric != null && !metric.isBlank()) {
            merged.add(metric.trim());
        }
        if (metrics != null) {
            for (String m : metrics) {
                if (m != null && !m.isBlank()) {
                    merged.add(m.trim());
                }
            }
        }
        return new ArrayList<>(merged);
    }
}

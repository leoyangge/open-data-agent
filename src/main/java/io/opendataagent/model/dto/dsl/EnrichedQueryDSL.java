package io.opendataagent.model.dto.dsl;

import lombok.Data;
import io.opendataagent.model.entity.dsl.DslRelation;

import java.util.List;

@Data
public class EnrichedQueryDSL {
    private String datasourceCode;
    private String mainEntity;
    private String mainPhysicalTable;
    private String mainPrimaryKey;
    private List<SelectColumn> selectColumns;
    private TimeBucket timeBucket;
    private EnrichedComparison comparison;
    private List<EnrichedJoin> joins;
    private List<WhereColumn> whereConditions;
    private List<String> groupBy;
    private List<WhereColumn> havingConditions;
    private List<OrderByColumn> orderBy;
    private Integer limit;
    private Integer offset;
    private EnrichedWindowRank windowRank;
    private boolean fillMissingBuckets;
    private List<EnrichedQueryDSL> drillAcrossBranches;
    /** Shared grouping dimension aliases (excluding timeBucket) across drillAcrossBranches */
    private List<String> drillAcrossSharedDimensionAliases;
    private boolean detailQuery;

    @Data
    public static class EnrichedWindowRank {
        /** Output column aliases to PARTITION BY (may include timeBucket alias, dimension/attribute aliases) */
        private List<String> partitionByAliases;
        /** Ordering columns (expressions are output column aliases on the inner CTE) */
        private List<OrderByColumn> orderBy;
        /** Maximum rank to retain (rank <= topN) */
        private Integer topN;
        /** ROW_NUMBER | RANK | DENSE_RANK */
        private String rankFunction;
        /** Output alias for rank column (defaults to "rn") */
        private String rankAlias;
    }

    @Data
    public static class EnrichedComparison {
        /** MOM | YOY | SHARE */
        private String type;
        /** Target metric alias in selectColumns */
        private String targetMetricAlias;
        /** Grouping dimension aliases (excluding timeBucket) */
        private List<String> dimensionAliases;
        /** Optional shifted previous-period time range conditions (for scalar MOM/YOY without timeBucket) */
        private String timeRangeColumn;
        private List<Object> previousPeriodParams;
        /** Expanded timeRange parameters for bucketed MOM/YOY so the earliest displayed bucket keeps its baseline */
        private List<Object> expandedTimeRangeParams;
        /** Outer display bounds [startInclusive, endExclusive] for bucketed MOM/YOY when timeRange was pre-expanded */
        private List<Object> displayBucketBounds;
        /** Index of the timeRange WhereColumn in whereConditions to swap for previous_period or pre-expanded base CTE */
        private int timeRangeWhereIndex = -1;
    }

    @Data
    public static class SelectColumn {
        private String expression;
        private String alias;
        private boolean metric;
    }

    @Data
    public static class TimeBucket {
        private String physicalColumn;
        private String granularity;
        private String alias;
        /** Optional inclusive start bound (java.sql.Date or java.sql.Timestamp) from timeRange for fillMissingBuckets */
        private Object rangeStart;
        /** Optional exclusive end bound (java.sql.Date or java.sql.Timestamp) from timeRange for fillMissingBuckets */
        private Object rangeEnd;
    }

    @Data
    public static class EnrichedJoin {
        private String joinType;
        private String physicalTable;
        private String tableAlias;
        private String onCondition;
        private DslRelation sourceRelation;
    }

    @Data
    public static class WhereColumn {
        private String expression;
        private boolean systemFilter;
        private List<Object> parameters;
    }

    @Data
    public static class OrderByColumn {
        private String expression;
        private String direction;
    }
}

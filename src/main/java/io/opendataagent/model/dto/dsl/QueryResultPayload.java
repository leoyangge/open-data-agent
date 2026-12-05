package io.opendataagent.model.dto.dsl;

import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured query result &amp; metric transparency payload emitted over SSE
 * ({@code [QUERY_RESULT_JSON]...[/QUERY_RESULT_JSON]}) for direct frontend table/chart rendering.
 */
@Data
public class QueryResultPayload {

    public static final String START_MARKER = "[QUERY_RESULT_JSON]";
    public static final String END_MARKER = "[/QUERY_RESULT_JSON]";
    private static final int MAX_UI_ROWS = 200;

    private String question;
    private String sql;
    private List<Object> params;
    private String datasourceCode;
    private double explainCost = -1.0;
    private long explainRows = -1L;
    private String chartHint; // KPI | LINE | BAR | PIE | TABLE
    private List<String> columns;
    private List<Map<String, Object>> rows;
    private int rowCount;
    private boolean truncated;
    private boolean hitSafetyLimit;
    private String truncationNotice;
    private List<MetricFormulaCard> metricDefinitions;
    private List<String> appliedFilters;

    @Data
    public static class MetricFormulaCard {
        private String metricCode;
        private String metricName;
        private String expression;
        private String filterExpression;
        private String unit;
        private String description;
    }

    public static QueryResultPayload fromSession(AgentSessionContext session) {
        return fromSession(session, 500);
    }

    public static QueryResultPayload fromSession(AgentSessionContext session, int safetyMaxRows) {
        if (session == null || session.getQueryResult() == null) {
            return null;
        }
        int safeCap = safetyMaxRows > 0 ? safetyMaxRows : 500;
        List<Map<String, Object>> rawRows = session.getQueryResult();
        QueryResultPayload payload = new QueryResultPayload();
        payload.setQuestion(session.getQuestion());
        payload.setSql(session.getSql());
        payload.setParams(session.getParams() == null ? List.of() : session.getParams());
        payload.setDatasourceCode(session.getDatasourceCode() == null ? "default" : session.getDatasourceCode());
        payload.setExplainCost(session.getExplainTotalCost());
        payload.setExplainRows(session.getExplainPlanRows());
        payload.setRowCount(rawRows.size());

        List<String> cols = new ArrayList<>();
        if (!rawRows.isEmpty() && rawRows.get(0) != null) {
            cols.addAll(rawRows.get(0).keySet());
        } else if (session.getEnrichedDsl() != null) {
            if (session.getEnrichedDsl().getTimeBucket() != null) {
                cols.add(session.getEnrichedDsl().getTimeBucket().getAlias());
            }
            if (session.getEnrichedDsl().getSelectColumns() != null) {
                for (EnrichedQueryDSL.SelectColumn c : session.getEnrichedDsl().getSelectColumns()) {
                    if (c != null && c.getAlias() != null) {
                        cols.add(c.getAlias());
                    }
                }
            }
        }
        payload.setColumns(cols);

        int limit = Math.min(rawRows.size(), MAX_UI_ROWS);
        payload.setTruncated(rawRows.size() > MAX_UI_ROWS);
        boolean hitSafety = rawRows.size() >= safeCap;
        payload.setHitSafetyLimit(hitSafety);
        if (hitSafety) {
            payload.setTruncationNotice("已触达安全查询上限（" + safeCap
                    + " 行），实际满足条件的数据可能更多，建议缩小时间范围、补充筛选条件或改用聚合统计"
                    + (payload.isTruncated() ? "（当前表格展示前 " + MAX_UI_ROWS + " 行）" : ""));
        } else if (payload.isTruncated()) {
            payload.setTruncationNotice("本次共返回 " + rawRows.size()
                    + " 行，前端表格仅展示前 " + MAX_UI_ROWS + " 行");
        }
        List<Map<String, Object>> safeRows = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            safeRows.add(new LinkedHashMap<>(rawRows.get(i)));
        }
        payload.setRows(safeRows);
        payload.setMetricDefinitions(buildMetricCards(session));
        payload.setAppliedFilters(buildAppliedFilters(session));
        payload.setChartHint(recommendChartHint(session, cols, rawRows.size()));
        return payload;
    }

    static String recommendChartHint(AgentSessionContext session, List<String> cols, int rowCount) {
        if (rowCount == 0 || cols.isEmpty()) {
            return "TABLE";
        }
        EnrichedQueryDSL enriched = session.getEnrichedDsl();
        SemanticQueryDSL dsl = session.getDsl();
        if (enriched != null && enriched.isDetailQuery()) {
            return "TABLE";
        }
        if (rowCount == 1 && (enriched == null || enriched.getTimeBucket() == null)) {
            return "KPI";
        }
        if (dsl != null && dsl.getComparison() != null
                && "SHARE".equalsIgnoreCase(dsl.getComparison().normalizedType())
                && rowCount <= 12) {
            return "PIE";
        }
        if (enriched != null && enriched.getTimeBucket() != null && rowCount >= 2) {
            return "LINE";
        }
        if (enriched != null && !enriched.isDetailQuery() && cols.size() >= 2 && cols.size() <= 5 && rowCount <= 30) {
            return "BAR";
        }
        return "TABLE";
    }

    private static List<MetricFormulaCard> buildMetricCards(AgentSessionContext session) {
        List<MetricFormulaCard> cards = new ArrayList<>();
        SemanticQueryDSL dsl = session.getDsl();
        DslCandidate cand = session.getCandidate();
        if (dsl == null || cand == null || cand.getMetrics() == null) {
            return cards;
        }
        List<String> selected = dsl.resolveMetrics();
        for (String code : selected) {
            for (DslMetric m : cand.getMetrics()) {
                if (m != null && code.equals(m.getMetricCode())) {
                    MetricFormulaCard card = new MetricFormulaCard();
                    card.setMetricCode(m.getMetricCode());
                    card.setMetricName(m.getMetricName());
                    card.setExpression(m.getExpression());
                    card.setFilterExpression(m.getFilterExpression());
                    card.setUnit(m.getUnit());
                    card.setDescription(m.getDescription());
                    cards.add(card);
                    break;
                }
            }
        }
        return cards;
    }

    private static List<String> buildAppliedFilters(AgentSessionContext session) {
        List<String> list = new ArrayList<>();
        SemanticQueryDSL dsl = session.getDsl();
        if (dsl != null) {
            if (dsl.getTimeRange() != null && dsl.getTimeRange().normalizedPreset() != null) {
                String p = dsl.getTimeRange().normalizedPreset();
                if ("CUSTOM".equals(p)) {
                    list.add("时间范围: " + dsl.getTimeRange().getStartDate() + " ~ " + dsl.getTimeRange().getEndDate());
                } else {
                    list.add("时间范围: " + p);
                }
            }
            if (dsl.getPresetFilters() != null && !dsl.getPresetFilters().isEmpty()) {
                for (String code : dsl.getPresetFilters()) {
                    String label = code;
                    if (session.getCandidate() != null && session.getCandidate().getNamedFilters() != null) {
                        for (DslFilter f : session.getCandidate().getNamedFilters()) {
                            if (f != null && code.equals(f.getFilterCode()) && f.getFilterName() != null) {
                                label = f.getFilterName() + " (" + code + ")";
                                break;
                            }
                        }
                    }
                    list.add("业务规则: " + label);
                }
            }
            if (dsl.getFilters() != null) {
                for (SemanticFilter f : dsl.getFilters()) {
                    if (f != null && f.resolveTargetCode() != null) {
                        String val = (f.getValues() != null && !f.getValues().isEmpty())
                                ? String.join(", ", f.getValues())
                                : String.valueOf(f.getValue());
                        list.add(f.resolveTargetCode() + " " + f.resolvedOperator() + " " + val);
                    }
                }
            }
        }
        if (session.getEnrichedDsl() != null && session.getEnrichedDsl().getWhereConditions() != null) {
            long sysCount = session.getEnrichedDsl().getWhereConditions().stream()
                    .filter(EnrichedQueryDSL.WhereColumn::isSystemFilter)
                    .count();
            if (sysCount > 0) {
                list.add("系统/行级权限规则已自动生效 (" + sysCount + " 条)");
            }
        }
        return list;
    }
}

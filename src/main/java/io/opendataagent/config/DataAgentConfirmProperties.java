package io.opendataagent.config;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * HITL SQL confirmation configuration with PG EXPLAIN-cost smart risk grading.
 */
@Data
@Component
@ConfigurationProperties(prefix = "data-agent.confirm")
public class DataAgentConfirmProperties {

    /** Master toggle: whether HITL approval is enabled (default true) */
    private boolean enabled = true;

    /**
     * Confirmation mode when enabled=true:
     * <ul>
     *   <li>{@code always}: always prompt user before execute_sql</li>
     *   <li>{@code smart}: auto-approve low-cost read-only queries based on EXPLAIN cost/rows &amp; complexity;
     *       prompt user only for high-cost, large-detail, multi-join, or sensitive-table queries</li>
     * </ul>
     */
    private String mode = "always";

    /** Confirmation wait timeout in milliseconds (default 5 minutes; treated as denied on timeout) */
    private long timeoutMs = 300_000L;

    /** Smart HITL threshold: PG EXPLAIN Total Cost above this triggers confirmation */
    private double smartCostThreshold = 500.0;

    /** Smart HITL threshold: PG EXPLAIN Plan Rows above this triggers confirmation */
    private long smartPlanRowsThreshold = 5_000L;

    /** Smart HITL threshold: JOIN count above this triggers confirmation */
    private int smartMaxAutoJoins = 2;

    /** Smart HITL: detail queries with limit above this trigger confirmation */
    private int smartDetailAutoLimit = 50;

    /** Optional list of sensitive physical table names that always require HITL approval */
    private List<String> sensitiveTables = new ArrayList<>();

    public record SmartHitlDecision(boolean requireConfirm, String reason) {
    }

    /**
     * Evaluates whether a query requires manual HITL confirmation.
     */
    public SmartHitlDecision evaluate(EnrichedQueryDSL enriched, double explainTotalCost, long explainPlanRows) {
        if (!enabled) {
            return new SmartHitlDecision(false, "HITL 已全局关闭");
        }
        String normalizedMode = mode == null ? "always" : mode.trim().toLowerCase(Locale.ROOT);
        if (!"smart".equals(normalizedMode)) {
            return new SmartHitlDecision(true, "强制人工确认模式 (mode=always)");
        }
        if (enriched != null && sensitiveTables != null && !sensitiveTables.isEmpty()) {
            String sensitiveHit = findSensitiveTable(enriched);
            if (sensitiveHit != null) {
                return new SmartHitlDecision(true, "命中敏感表 [" + sensitiveHit + "]");
            }
        }
        if (explainTotalCost < 0 || explainPlanRows < 0) {
            return new SmartHitlDecision(true, "缺少 EXPLAIN 成本评估，安全回退人工确认");
        }
        if (explainTotalCost > smartCostThreshold) {
            return new SmartHitlDecision(true,
                    String.format("EXPLAIN 预估代价 %.1f 超过阈值 %.1f", explainTotalCost, smartCostThreshold));
        }
        if (explainPlanRows > smartPlanRowsThreshold) {
            return new SmartHitlDecision(true,
                    String.format("EXPLAIN 预估扫描行数 %d 超过阈值 %d", explainPlanRows, smartPlanRowsThreshold));
        }
        if (enriched != null) {
            int joins = enriched.getJoins() == null ? 0 : enriched.getJoins().size();
            if (joins > smartMaxAutoJoins) {
                return new SmartHitlDecision(true,
                        String.format("多表关联数量 %d 超过自动放行上限 %d", joins, smartMaxAutoJoins));
            }
            int limit = enriched.getLimit() == null ? 1000 : enriched.getLimit();
            if (enriched.isDetailQuery() && limit > smartDetailAutoLimit) {
                return new SmartHitlDecision(true,
                        String.format("明细查询上限 %d 行超过自动放行上限 %d", limit, smartDetailAutoLimit));
            }
        }
        return new SmartHitlDecision(false,
                String.format("低风险只读查询自动放行 (cost=%.1f, rows=%d)", explainTotalCost, explainPlanRows));
    }

    private String findSensitiveTable(EnrichedQueryDSL enriched) {
        List<String> normalized = sensitiveTables.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .toList();
        if (normalized.isEmpty()) {
            return null;
        }
        if (matchesSensitive(enriched.getMainPhysicalTable(), normalized)) {
            return enriched.getMainPhysicalTable();
        }
        if (enriched.getJoins() != null) {
            for (EnrichedQueryDSL.EnrichedJoin j : enriched.getJoins()) {
                if (j != null && matchesSensitive(j.getPhysicalTable(), normalized)) {
                    return j.getPhysicalTable();
                }
            }
        }
        return null;
    }

    private static boolean matchesSensitive(String table, List<String> sensitiveList) {
        if (table == null || table.isBlank()) {
            return false;
        }
        String lower = table.trim().toLowerCase(Locale.ROOT);
        String bare = lower.contains(".") ? lower.substring(lower.lastIndexOf('.') + 1) : lower;
        return sensitiveList.contains(lower) || sensitiveList.contains(bare);
    }
}

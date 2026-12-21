package io.opendataagent.agent;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Local in-process tools for Open Data Agent:
 * <ul>
 *   <li>{@code call_sql_agent}: deterministic NL2DSL2SQL + HITL execution via {@link SqlHitlRunner}</li>
 *   <li>{@code analyze_root_cause}: deterministic multi-dimension drill-down via {@link RootCauseAnalysisService}</li>
 * </ul>
 */
@Slf4j
@Component
public class DataAgentTools {

    private final SqlHitlRunner sqlHitlRunner;
    private final HostTraceRecorder traceRecorder;
    private final RootCauseAnalysisService rootCauseAnalysisService;

    public DataAgentTools(
            SqlHitlRunner sqlHitlRunner,
            HostTraceRecorder traceRecorder) {
        this(sqlHitlRunner, traceRecorder, null);
    }

    @Autowired
    public DataAgentTools(
            SqlHitlRunner sqlHitlRunner,
            HostTraceRecorder traceRecorder,
            @Autowired(required = false) RootCauseAnalysisService rootCauseAnalysisService) {
        this.sqlHitlRunner = sqlHitlRunner;
        this.traceRecorder = traceRecorder;
        this.rootCauseAnalysisService = rootCauseAnalysisService;
    }

    @Tool(name = "call_sql_agent", description = """
            将数据查询类子问题交由本地语义查数管线（NL2DSL2SQL）执行。
            适用于指标统计、多维对比、明细查询、排名 Top-N 等需要查询数据库的问题。
            执行 SQL 前可能需要用户确认。
            """)
    public String callSqlAgent(
            @ToolParam(name = "query", description = "子问题原文") String query,
            DataAgentChatContext chatCtx) {
        if (query == null || query.isBlank()) {
            return "SQL Agent 调用失败: query 为空";
        }
        String trimmed = query.trim();
        if (chatCtx != null) {
            log.info("[HITL] Local SQL Pipeline, sessionId={}, query={}",
                    chatCtx.getSessionId(), trimmed);
            if (traceRecorder != null) {
                try (var timer = traceRecorder.timedStep(
                        chatCtx.resolveTraceKey(), "call_sql_agent", trimmed)) {
                    return sqlHitlRunner.run(trimmed, chatCtx);
                }
            }
            return sqlHitlRunner.run(trimmed, chatCtx);
        }
        return sqlHitlRunner.runNonInteractive(trimmed);
    }

    @Tool(name = "analyze_root_cause", description = """
            对指定业务指标执行确定性多维自动下钻归因分析（例如「为什么良品率偏低」「停机时长异常的原因是什么」「本月产量下降由哪个车间/产线引起」）。
            传入 timeRangePreset 时自动执行双期变化贡献归因（对可加指标算变化贡献度，对比率指标做自身变化+结构变化一阶分解）；
            不传时间窗时执行单期加权横向诊断，全程复用只读数据源与行级权限。
            """)
    public String analyzeRootCause(
            @ToolParam(name = "metric", description = "目标指标名称或编码，如 yield_rate / 良品率 / total_output / 总产量 / total_downtime / 停机时长")
            String metric,
            @ToolParam(name = "direction", required = false,
                    description = "异常方向：DROP(偏低/下降) 或 SPIKE(偏高/飙升)，可留空按指标元数据极性自动推断")
            String direction,
            @ToolParam(name = "timeRangePreset", required = false,
                    description = "可选相对时间范围（用于双期变化归因）：YESTERDAY/LAST_7_DAYS/LAST_30_DAYS/THIS_WEEK/LAST_WEEK/THIS_MONTH/LAST_MONTH")
            String timeRangePreset,
            @ToolParam(name = "compareMode", required = false,
                    description = "可选对比方式：MOM(环比，默认) 或 YOY(同比)")
            String compareMode,
            @ToolParam(name = "filterDimension", required = false,
                    description = "可选限定维度编码（如 workshop_name），用于限定在特定车间/产线内下钻")
            String filterDimension,
            @ToolParam(name = "filterValue", required = false,
                    description = "可选限定维度值（如 冲压车间），需与 filterDimension 同时提供")
            String filterValue,
            DataAgentChatContext chatCtx) {
        if (rootCauseAnalysisService == null) {
            return "归因分析服务未启用";
        }
        String domainCode = chatCtx != null ? chatCtx.getDomainCode() : null;
        var userCtx = chatCtx != null ? chatCtx.getUserContext() : java.util.Map.<String, String>of();
        try {
            if (chatCtx != null && traceRecorder != null) {
                traceRecorder.step(chatCtx.resolveTraceKey(), "analyze_root_cause",
                        "metric=" + metric + ", direction=" + direction
                                + ", range=" + timeRangePreset + ", compare=" + compareMode);
            }
            RootCauseAnalysisService.RootCauseReport report = rootCauseAnalysisService.analyze(
                    metric, direction, timeRangePreset, compareMode,
                    filterDimension, filterValue, null, domainCode, userCtx);
            return report.toMarkdownSummary();
        } catch (Exception e) {
            log.warn("[RootCause] 归因下钻失败: metric={}, error={}", metric, e.getMessage());
            return "归因下钻失败: " + e.getMessage() + "，可改用 call_sql_agent 手动分维度查询。";
        }
    }
}

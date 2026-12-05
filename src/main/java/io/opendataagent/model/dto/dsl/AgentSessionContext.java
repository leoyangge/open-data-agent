package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 单次 Multi-Agent 查询的会话上下文。
 * <p>
 * 通过 {@link io.agentscope.core.agent.RuntimeContext#put(Class, Object)} 注入，
 * 工具方法参数可直接接收本类型（框架自动注入，无需 {@code @ToolParam}）。
 */
@Data
public class AgentSessionContext {

    /** 会话 ID（供 Bad Case 记录溯源） */
    private String sessionId;

    /** 业务域过滤（可选，如 manufacturing） */
    private String domainCode;

    /** 路由到的业务数据源编码（默认 default） */
    private String datasourceCode;

    /** 行级权限上下文参数（如 plantArea / tenantId） */
    private Map<String, String> userContext;

    /** 当前子问题原文 */
    private String question;

    /** 意图类型名，如 METRIC_QUERY */
    private String intent;

    /** 意图识别完整结果 */
    private IntentResult intentResult;

    /** 检索候选集 */
    private DslCandidate candidate;

    /** 候选元数据文本上下文 */
    private String candidateContext;

    /** 语义 DSL */
    private SemanticQueryDSL dsl;

    /** 语义 DSL JSON */
    private String dslJson;

    /** 富化后 DSL */
    private EnrichedQueryDSL enrichedDsl;

    /** 富化后 DSL JSON */
    private String enrichedDslJson;

    /** 翻译后 SQL */
    private String sql;

    /** SQL 参数 */
    private List<Object> params;

    /** PG EXPLAIN 预估总代价（未执行或解析失败时为 -1） */
    private double explainTotalCost = -1.0;

    /** PG EXPLAIN 预估行数（未执行或解析失败时为 -1） */
    private long explainPlanRows = -1L;

    /** 查询结果 */
    private List<Map<String, Object>> queryResult;
}

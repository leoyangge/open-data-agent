package io.opendataagent.agent.trace;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 单次 Open Data Agent 请求的可观测 trace 记录。
 */
@Data
public class HostTraceRecord {

    /** 状态：运行中 */
    public static final String STATUS_RUNNING = "RUNNING";

    /** 状态：已完成 */
    public static final String STATUS_COMPLETED = "COMPLETED";

    /** 状态：失败 */
    public static final String STATUS_FAILED = "FAILED";

    /** 状态：已取消 */
    public static final String STATUS_CANCELLED = "CANCELLED";

    /** 通道：通用对话 */
    public static final String CHANNEL_CHAT = "CHAT";

    /** 通道：对话直通 Fast-Path */
    public static final String CHANNEL_CHAT_FAST_PATH = "CHAT_FAST_PATH";

    /** 通道：对话 ReAct Agent */
    public static final String CHANNEL_CHAT_REACT = "CHAT_REACT";

    /** 通道：标准 MCP Server 工具调用 */
    public static final String CHANNEL_MCP = "MCP";

    /** 单轮 Trace 唯一 ID（UUID，同会话多轮各自独立保存） */
    private String traceId;

    /** 会话 ID */
    private String sessionId;

    /** 用户 ID */
    private String userId;

    /** 请求通道 */
    private String channel = CHANNEL_CHAT;

    /** 工具名称（如 MCP 工具名） */
    private String toolName;

    /** 业务域编码 */
    private String domainCode;

    /** 用户问题 */
    private String question;

    /** 查询意图类型 */
    private String intent;

    /** 复杂度档位（fast / strong） */
    private String tier;

    /** 选中模型名 */
    private String modelName;

    /** 运行状态 */
    private String status = STATUS_RUNNING;

    /** 开始时间毫秒 */
    private long startTimeMs;

    /** 结束时间毫秒 */
    private long endTimeMs;

    /** 总耗时毫秒 */
    private long durationMs;

    /** 生成的结构化语义查询 DSL JSON */
    private String dslJson;

    /** 最终待执行 SQL（HITL 提取） */
    private String sql;

    /** PostgreSQL EXPLAIN 预估代价 */
    private Double explainCost;

    /** PostgreSQL EXPLAIN 预估行数 */
    private Long explainPlanRows;

    /** SQL 实际返回行数 */
    private Integer rowCount;

    /** HITL 是否批准 */
    private Boolean hitlApproved;

    /** 失败阶段 */
    private String failureStage;

    /** 失败/取消原因 */
    private String error;

    /** 阶段时间线 */
    private List<Step> steps = new ArrayList<>();

    /** 工具调用记录（host 层 + sql 层，按事件顺序） */
    private List<ToolCallRecord> toolCalls = new ArrayList<>();

    /** LLM 调用记录（host 层 + sql 层，按事件顺序） */
    private List<LlmCallRecord> llmCalls = new ArrayList<>();

    /** 单调递增序号（仅用于同毫秒内稳定排序，不对外展示） */
    @JsonIgnore
    private long seq;

    /**
     * 单个执行阶段。
     */
    @Data
    public static class Step {
        /** 阶段名，如 route-model / call_sql_agent / sql_confirm */
        private String name;

        /** 阶段详情 */
        private String detail;

        /** 记录时间毫秒 */
        private long timeMs;

        /** 阶段耗时毫秒（0 表示时间点事件，未计量耗时） */
        private long durationMs;
    }

    /**
     * 单次工具调用记录。
     */
    @Data
    public static class ToolCallRecord {

        /** 层：host（编排器） / sql（SQL Agent 内层） */
        private String layer;

        /** 工具名，如 execute_sql */
        private String name;

        /** 工具调用 ID（AgentScope ToolUseBlock.id） */
        private String toolCallId;

        /** 结果状态：SUCCESS / ERROR / DENIED / INTERRUPTED 等 */
        private String state;

        /** 调用开始时间毫秒 */
        private long startTimeMs;

        /** 调用耗时毫秒 */
        private long durationMs;
    }

    /**
     * 单次 LLM 调用记录。
     */
    @Data
    public static class LlmCallRecord {

        /** 层：host（编排器） / sql（SQL Agent 内层） */
        private String layer;

        /** 调用开始时间毫秒 */
        private long startTimeMs;

        /** 调用耗时毫秒 */
        private long durationMs;

        /** 输入 token 数（事件未携带 usage 时为 null） */
        private Integer inputTokens;

        /** 输出 token 数 */
        private Integer outputTokens;

        /** 总 token 数 */
        private Integer totalTokens;
    }
}

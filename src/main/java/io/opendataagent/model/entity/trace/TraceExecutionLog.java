package io.opendataagent.model.entity.trace;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 全链路执行追踪日志实体，对应 {@code data_agent.trace_execution_log}。
 */
@Data
@TableName("trace_execution_log")
public class TraceExecutionLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 单轮追踪唯一标识（UUID） */
    private String traceId;

    /** 会话标识 */
    private String sessionId;

    /** 用户标识（可空） */
    private String userId;

    /** 请求通道（CHAT / CHAT_FAST_PATH / CHAT_REACT / MCP） */
    private String channel;

    /** MCP 工具名或调用入口名 */
    private String toolName;

    /** 所属业务域编码（默认 default） */
    private String domainCode;

    /** 用户原始问句 */
    private String question;

    /** 识别出的查询意图 */
    private String intent;

    /** 模型路由档位（fast / strong） */
    private String tier;

    /** 选中的模型名 */
    private String modelName;

    /** 运行状态（RUNNING / COMPLETED / FAILED / CANCELLED） */
    private String status;

    /** 生成的结构化语义查询 DSL JSON */
    private String dslJson;

    /** 编译后的最终只读 PostgreSQL SQL */
    private String compiledSql;

    /** PostgreSQL EXPLAIN 预估执行代价 */
    private Double explainCost;

    /** PostgreSQL EXPLAIN 预估扫描行数 */
    private Long explainPlanRows;

    /** 实际返回行数 */
    private Integer rowCount;

    /** HITL 人工审批结果 */
    private Boolean hitlApproved;

    /** 失败阶段 */
    private String failureStage;

    /** 失败/取消原因 */
    private String errorMessage;

    /** 阶段时间线 JSON 数组 */
    private String stepsJson;

    /** 工具调用记录 JSON 数组 */
    private String toolCallsJson;

    /** LLM 调用记录 JSON 数组 */
    private String llmCallsJson;

    /** 开始时间（毫秒） */
    private Long startTimeMs;

    /** 结束时间（毫秒） */
    private Long endTimeMs;

    /** 总耗时（毫秒） */
    private Long durationMs;

    /** 入库时间 */
    private OffsetDateTime createdAt;
}

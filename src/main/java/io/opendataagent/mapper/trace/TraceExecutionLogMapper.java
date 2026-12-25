package io.opendataagent.mapper.trace;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.opendataagent.model.entity.trace.TraceExecutionLog;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 全链路执行追踪日志 Mapper（全部显式 XML PostgreSQL SQL）。
 */
public interface TraceExecutionLogMapper extends BaseMapper<TraceExecutionLog> {

    /**
     * 按 {@code trace_id} 幂等写入或更新执行追踪记录。
     *
     * @param record 追踪日志实体
     * @return 受影响行数
     */
    int upsertTrace(TraceExecutionLog record);

    /**
     * 按 {@code trace_id} 精确查询单条执行追踪记录。
     *
     * @param traceId 追踪唯一 ID
     * @return 追踪记录或 null
     */
    TraceExecutionLog selectByTraceId(@Param("traceId") String traceId);

    /**
     * 按 {@code session_id} 查询该会话最新一条执行追踪记录。
     *
     * @param sessionId 会话 ID
     * @return 最新追踪记录或 null
     */
    TraceExecutionLog selectLatestBySessionId(@Param("sessionId") String sessionId);

    /**
     * 按可选通道、状态、业务域过滤查询最近执行追踪列表（按 {@code start_time_ms DESC, id DESC} 排序）。
     *
     * @param channel    可选通道过滤
     * @param status     可选状态过滤
     * @param domainCode 可选业务域过滤
     * @param limit      返回条数上限
     * @return 追踪记录列表
     */
    List<TraceExecutionLog> selectRecent(
            @Param("channel") String channel,
            @Param("status") String status,
            @Param("domainCode") String domainCode,
            @Param("limit") int limit);

    /**
     * 清理超过保留天数的历史追踪记录。
     *
     * @param retentionDays 保留天数
     * @return 删除行数
     */
    int deleteExpiredBefore(@Param("retentionDays") int retentionDays);
}

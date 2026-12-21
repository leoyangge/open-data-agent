package io.opendataagent.mapper.memory;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 会话流水 Mapper。
 */
public interface MemorySessionArchiveMapper extends BaseMapper<MemorySessionArchive> {

    /**
     * 按 sessionId 查询最近 N 条对话流水（显式 XML PG SQL）。
     *
     * @param sessionId 会话 ID
     * @param limit     返回条数上限
     * @return 按时间倒序的最近对话流水
     */
    List<MemorySessionArchive> selectRecentBySessionId(
            @Param("sessionId") String sessionId,
            @Param("limit") int limit);

    /**
     * 按 sessionId 查询指定时间点之后的增量轮次（正序，显式 XML PG SQL）。
     */
    List<MemorySessionArchive> selectBySessionIdAfter(
            @Param("sessionId") String sessionId,
            @Param("afterCreatedAt") OffsetDateTime afterCreatedAt);

    /**
     * 找"已结束且有新增轮次待摘要"的会话候选：
     * 末轮早于闲置阈值，且摘要表无记录或末轮时间晚于上次摘要记录的 last_turn_at（支持复用老 sessionId 增量重压缩）。
     *
     * @param idleMinutes 闲置分钟数
     * @return 候选列表（sessionId / userId / domainCode / lastTurnAt / turnCount）
     */
    @Select("""
            SELECT a.session_id AS "sessionId",
                   MAX(a.user_id) AS "userId",
                   COALESCE(MAX(a.domain_code), 'default') AS "domainCode",
                   MAX(a.created_at) AS "lastTurnAt",
                   COUNT(*) AS "turnCount"
            FROM memory_session_archive a
            LEFT JOIN memory_session_summary s ON a.session_id = s.session_id
            GROUP BY a.session_id, s.last_turn_at
            HAVING MAX(a.created_at) < now() - (#{idleMinutes} * interval '1 minute')
               AND (s.last_turn_at IS NULL OR MAX(a.created_at) > s.last_turn_at)
            """)
    List<Map<String, Object>> findFinishedSessions(@Param("idleMinutes") int idleMinutes);

    /**
     * 清理超过保留天数且所属会话已完成摘要入库的历史流水（绝不删除尚未被摘要覆盖的轮次）。
     *
     * @param retentionDays 保留天数（必须大于 0）
     * @return 删除行数
     */
    @Delete("""
            DELETE FROM memory_session_archive a
            WHERE a.created_at < now() - (#{retentionDays} * interval '1 day')
              AND EXISTS (
                  SELECT 1 FROM memory_session_summary s
                  WHERE s.session_id = a.session_id
                    AND s.last_turn_at IS NOT NULL
                    AND a.created_at <= s.last_turn_at
              )
            """)
    int deleteExpiredSummarized(@Param("retentionDays") int retentionDays);
}

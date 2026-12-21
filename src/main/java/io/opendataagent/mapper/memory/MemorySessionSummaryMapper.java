package io.opendataagent.mapper.memory;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 会话摘要 Mapper（支持业务域隔离与 pgvector 混合语义召回）。
 */
public interface MemorySessionSummaryMapper extends BaseMapper<MemorySessionSummary> {

    /**
     * 按 sessionId 查询单条会话摘要（显式 XML PG SQL）。
     */
    MemorySessionSummary selectBySessionId(@Param("sessionId") String sessionId);

    /**
     * 查询指定用户待消化的增量会话摘要（id &gt; seenId 或 summarized_at &gt; updatedAfter，显式 XML PG SQL）。
     */
    List<MemorySessionSummary> selectFreshByUserId(
            @Param("userId") String userId,
            @Param("seenId") long seenId,
            @Param("updatedAfter") OffsetDateTime updatedAfter);

    /**
     * 删除指定用户的全部会话摘要（显式 XML PG SQL）。
     */
    int deleteByUserId(@Param("userId") String userId);

    /**
     * 覆盖式写入会话摘要（session_id 冲突则更新）。
     */
    @Insert("""
            INSERT INTO memory_session_summary
                (session_id, user_id, domain_code, summary, turn_count, first_turn_at, last_turn_at, summarized_at)
            VALUES (#{sessionId}, #{userId}, COALESCE(#{domainCode}, 'default'), #{summary}, #{turnCount},
                    #{firstTurnAt}, #{lastTurnAt}, now())
            ON CONFLICT (session_id) DO UPDATE SET
                domain_code = COALESCE(EXCLUDED.domain_code, memory_session_summary.domain_code),
                summary = EXCLUDED.summary,
                turn_count = EXCLUDED.turn_count,
                first_turn_at = EXCLUDED.first_turn_at,
                last_turn_at = EXCLUDED.last_turn_at,
                summarized_at = now()
            """)
    int upsert(MemorySessionSummary summary);

    /**
     * 更新会话摘要的 pgvector 向量。
     */
    @Update("""
            UPDATE memory_session_summary
            SET summary_embedding = CAST(#{vectorLiteral} AS vector)
            WHERE session_id = #{sessionId}
            """)
    int updateEmbedding(@Param("sessionId") String sessionId,
                        @Param("vectorLiteral") String vectorLiteral);

    /**
     * 指定用户已有摘要的最大 id（画像增量游标起点）。
     */
    @Select("SELECT COALESCE(MAX(id), 0) FROM memory_session_summary WHERE user_id = #{userId}")
    long maxSummaryId(@Param("userId") String userId);

    /**
     * 摘要表中出现过的全部用户。
     */
    @Select("SELECT DISTINCT user_id FROM memory_session_summary WHERE user_id IS NOT NULL")
    List<String> selectDistinctUserIds();

    /**
     * 查询指定用户最近 N 条会话摘要（全业务域，向下兼容）。
     */
    @Select("""
            SELECT id, session_id, user_id, domain_code, summary, turn_count,
                   first_turn_at, last_turn_at, summarized_at
            FROM memory_session_summary
            WHERE user_id = #{userId}
            ORDER BY summarized_at DESC
            LIMIT #{limit}
            """)
    List<MemorySessionSummary> selectRecentByUserId(
            @Param("userId") String userId,
            @Param("limit") int limit);

    /**
     * 查询指定用户在指定业务域下最近 N 条会话摘要。
     */
    @Select("""
            SELECT id, session_id, user_id, domain_code, summary, turn_count,
                   first_turn_at, last_turn_at, summarized_at
            FROM memory_session_summary
            WHERE user_id = #{userId}
              AND domain_code = #{domainCode}
            ORDER BY summarized_at DESC
            LIMIT #{limit}
            """)
    List<MemorySessionSummary> selectRecentByUserAndDomain(
            @Param("userId") String userId,
            @Param("domainCode") String domainCode,
            @Param("limit") int limit);

    /**
     * 按 pgvector 余弦距离查询指定用户在指定业务域下语义最相关的历史会话摘要。
     */
    @Select("""
            SELECT id, session_id, user_id, domain_code, summary, turn_count,
                   first_turn_at, last_turn_at, summarized_at
            FROM memory_session_summary
            WHERE user_id = #{userId}
              AND domain_code = #{domainCode}
              AND summary_embedding IS NOT NULL
            ORDER BY summary_embedding <=> CAST(#{vectorLiteral} AS vector) ASC
            LIMIT #{limit}
            """)
    List<MemorySessionSummary> selectSemanticByUserAndDomain(
            @Param("userId") String userId,
            @Param("domainCode") String domainCode,
            @Param("vectorLiteral") String vectorLiteral,
            @Param("limit") int limit);
}

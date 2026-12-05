package io.opendataagent.memory;

import io.opendataagent.model.dto.dsl.SemanticSessionSnapshot;

import java.util.List;

/**
 * 会话语义快照存储接口：短期记忆的读写边界。
 * <p>
 * 当前实现为 Redis（{@code impl.RedisSessionSnapshotStore}）：
 * 每会话维护最近 N 轮（默认 3 轮）语义快照滑动栈（仅当 SQL 查询成功产出 DSL 时更新，防 SOP/闲聊冲掉槽位），重启不丢。
 * 完整问答流水只写 PG {@code memory_session_archive}，不在 Redis 再存一份。
 * 读取失败一律返回 null / 空列表（等价失忆，查询主流程继续），写入失败仅告警。
 */
public interface SessionSnapshotStore {

    /**
     * 获取指定会话的最近一次语义快照。
     *
     * @param sessionId 会话 ID
     * @return 最新语义快照；无记录或存储异常时返回 null
     */
    SemanticSessionSnapshot get(String sessionId);

    /**
     * 获取指定会话的最近 N 轮语义快照栈（按时间从早到晚排列，最后一条为最新一轮）。
     *
     * @param sessionId 会话 ID
     * @return 快照列表；无记录或存储异常时返回空列表
     */
    default List<SemanticSessionSnapshot> getHistory(String sessionId) {
        SemanticSessionSnapshot latest = get(sessionId);
        return latest == null ? List.of() : List.of(latest);
    }

    /**
     * 压入/更新指定会话的语义 DSL 快照（同一轮重复写入自动合并去重，超出上限淘汰最旧一轮）。
     *
     * @param sessionId 会话 ID
     * @param snapshot  含非空 DSL 的语义快照
     */
    void putSnapshot(String sessionId, SemanticSessionSnapshot snapshot);

    /**
     * 清除指定会话在短期存储中的所有语义快照。
     *
     * @param sessionId 会话 ID
     */
    default void delete(String sessionId) {
        // Optional for custom/mock implementations
    }
}

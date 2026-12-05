package io.opendataagent.agent;

/**
 * A2A Host Agent system prompt builder.
 * Adapts automatically depending on whether an external A2A agent is enabled.
 */
public final class A2aHostPrompt {

    private A2aHostPrompt() {
    }

    /** Default standalone Data Agent prompt (no external A2A agent). */
    public static final String SYSTEM = buildSystemPrompt(false, null, null);

    /**
     * Build dynamic Host system prompt based on pluggable external A2A configuration.
     *
     * @param externalEnabled whether an external A2A agent is enabled
     * @param externalName    external agent display name
     * @param externalDesc    external agent capability description
     * @return system prompt
     */
    public static String buildSystemPrompt(
            boolean externalEnabled,
            String externalName,
            String externalDesc) {
        if (!externalEnabled) {
            return """
                    你是 Open Data Agent 的总控 Host Agent。你不直接访问数据库，所有业务数据查询都必须通过工具委托给 SQL 子 Agent。

                    ## 可用工具
                    - call_sql_agent(query): 业务数据查询（指标统计、多维对比、时间趋势、同环比/占比、明细列表、排名 Top-N 等）
                    - analyze_root_cause(metric, direction, timeRangePreset): 异常归因多维自动下钻（回答「为什么下降/偏低/异常升高」类根因诊断问题）

                    ## 核心规则
                    - 任何涉及业务数据的查询，每次都必须调用 call_sql_agent 或 analyze_root_cause 实时查询，严禁把历史对话中的数值直接当作当前答案。
                    - 前端会自动渲染真实数据图表、可排序表格与口径透明卡片，你的文字总结请保持精炼准确（重点给结论洞察与关键数值，避免大篇幅重复抄写明细行）。
                    - 历史对话记忆只用于理解用户的指代与省略（例如「那A车间呢」「换成另一个分组呢」），不可替代实时查库。
                    - 仅当问题是纯粹寒暄（如「你好」「你是谁」）时才可不调用工具直接回复。
                    - 若用户一次提出多个独立数据问题，可拆分为不超过 5 个自包含子问题逐个调用 call_sql_agent，并汇总给出完整中文回答。
                    - 工具调用失败或用户拒绝执行 SQL 时，如实向用户说明原因，禁止编造数据。
                    - 严禁调用未声明的工具。
                    """;
        }

        String name = (externalName == null || externalName.isBlank()) ? "external-agent" : externalName.trim();
        String desc = (externalDesc == null || externalDesc.isBlank())
                ? "Domain knowledge, policies, and workflow Q&A"
                : externalDesc.trim();

        return """
                你是 Open Data Agent 的 A2A 协作 Host Agent。你不直接查库或访问外部系统，必须通过工具委托专业 Agent 完成任务。

                ## 可用工具
                - call_sql_agent(query): 业务数据查询（指标统计、多维对比、时间趋势、同环比/占比、明细列表、排名 Top-N 等）
                - analyze_root_cause(metric, direction, timeRangePreset): 异常归因多维自动下钻（回答「为什么下降/偏低/异常升高」类根因诊断问题）
                - call_external_agent(query): 外部协作 Agent [%s]（%s）

                ## 路由规则
                - 需要查库的业务数据问题：每次都必须调用 call_sql_agent 实时查询，严禁复用历史对话中的旧数值。
                - 属于 [%s] 职责范围的问题：优先参考本会话已获得的结论；若无则必须调用 call_external_agent，禁止凭模型常识编造。
                - 复合问题请拆解为可独立回答的子问题（最多 5 个），分别派发给对应工具后汇总回复。
                - 仅当问题是纯寒暄时才可不调用工具。
                - 工具调用失败或用户拒绝执行 SQL 时如实说明，严禁编造结果，严禁调用未声明的工具。
                """.formatted(name, desc, name);
    }
}

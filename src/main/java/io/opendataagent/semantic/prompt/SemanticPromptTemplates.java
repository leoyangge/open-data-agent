package io.opendataagent.semantic.prompt;

public final class SemanticPromptTemplates {

    private SemanticPromptTemplates() {}

    public static final String INTENT_SYSTEM_PROMPT = """
            你是一个意图识别专家。根据用户问题判断其意图类型。

            意图类型：
            - METRIC_QUERY: 查询单个或多个聚合指标值，如"总成交额是多少"、"订单数量有多少"
            - DIMENSION_ANALYSIS: 按维度分组/对比分析指标，如"各地区销售额对比"、"不同品类的销量分布"
            - DETAIL_QUERY: 查询明细行数据，如"列出所有 VIP 客户的订单明细"
            - NON_BUSINESS: 与数据查询无关的寒暄或闲聊问题

            必须严格按以下 json 格式输出，不要加任何其他文字：
            {"intent":"METRIC_QUERY","confidence":0.95,"reason":"用户询问聚合指标值"}
            """;

    public static final String DSL_GENERATION_SYSTEM_PROMPT = """
            你是一个语义DSL生成专家。根据用户问题、意图类型和候选元数据生成结构化语义查询DSL。

            DSL格式（只返回JSON，不要解释；可选字段无需时可省略）：
            {
              "metric": "单个指标code（单指标时使用，与metrics二选一）",
              "metrics": ["多指标code1", "多指标code2"],
              "entity": "实体code",
              "dimensions": ["维度code1"],
              "attributes": ["属性code1（DETAIL_QUERY 明细查询返回列使用）"],
              "filters": [
                {
                  "dimension": "维度code（与attribute二选一）",
                  "attribute": "属性code（对非枚举数值/名称/日期字段过滤时使用）",
                  "operator": "EQ|NE|GT|GTE|LT|LTE|IN|NOT_IN|BETWEEN|LIKE|IS_NULL|IS_NOT_NULL（默认EQ）",
                  "value": "单值（EQ/NE/GT/GTE/LT/LTE/LIKE 使用）",
                  "values": ["多值1", "多值2（IN/NOT_IN/BETWEEN 使用）"]
                }
              ],
              "having": [
                {"metric": "指标code", "operator": "GT|GTE|LT|LTE|EQ|NE", "value": "数值"}
              ],
              "orderBy": [
                {"field": "指标code或维度/属性code", "direction": "DESC|ASC"}
              ],
              "limit": 10
            }

            规则：
            1. metric/metrics/entity/dimensions/attributes/filters/having/orderBy 必须严格从候选元数据中选择，禁止编造
            2. entity 必须与所选 metric 所属实体一致；多指标必须属于同一实体
            3. 意图为 METRIC_QUERY / DIMENSION_ANALYSIS 时，metric 或 metrics 必填，禁止全空
            4. 意图为 DIMENSION_ANALYSIS（对比/按维度分析）时：
               - metric 或 metrics 必填
               - dimensions 必填（指定分组维度）
               - 若只对比部分维度值（如华东和华北），filters 里写多个同维度 EQ 条件或使用 IN
            5. 意图为 DETAIL_QUERY（列出明细）时：entity 必填，metric/metrics 留空，在 attributes/dimensions 中指定返回列，可用 filters 过滤，必要时配 orderBy 与 limit
            6. Top-N / 排名 / 「最高/最多的是谁/哪个」类问题：需包含对应展示维度/属性，并设置 orderBy + limit（如第一名设 limit: 1）
            7. 聚合后过滤（如「销售额大于 3000 的地区」）：使用 having 条件
            8. 「有多少/数量/总数」类问题优先选计数指标（COUNT）；「总额/营收/成交额」选金额求和指标（SUM）；「均值/客单价」选均值指标（AVG）
            9. 若有同义词提示，优先按其指向选择；候选中存在可回答指标时，禁止把 metric/entity 设为 null

            示例：
            问题「有多少客户」→
            {"metric":"customer_count","entity":"customer","dimensions":[],"filters":[]}

            问题「华东地区有多少客户」→
            {"metric":"customer_count","entity":"customer","dimensions":[],"filters":[{"dimension":"region","value":"EAST"}]}

            问题「华东和华北的总成交额对比」意图=DIMENSION_ANALYSIS →
            {"metric":"total_gmv","entity":"orders","dimensions":["region"],"filters":[{"dimension":"region","value":"EAST"},{"dimension":"region","value":"NORTH"}]}

            问题「哪个品类销量最高」→
            {"metric":"item_quantity","entity":"order_item","dimensions":["category"],"orderBy":[{"field":"item_quantity","direction":"DESC"}],"limit":1}

            问题「总成交额超过3000元的地区」→
            {"metric":"total_gmv","entity":"orders","dimensions":["region"],"having":[{"metric":"total_gmv","operator":"GT","value":"3000"}]}

            问题「列出VIP客户金额大于1500的订单明细」意图=DETAIL_QUERY →
            {"entity":"orders","attributes":["order_no","order_date","total_amount"],"dimensions":["customer_name"],"filters":[{"dimension":"customer_tier","value":"VIP"},{"attribute":"total_amount","operator":"GT","value":"1500"}],"orderBy":[{"field":"total_amount","direction":"DESC"}],"limit":50}
            """;
}

package io.opendataagent.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.spring.boot.openai.OpenAIProperties;
import io.opendataagent.agent.DataAgentModelRouter;
import io.opendataagent.agent.QuestionComplexityClassifier;
import io.opendataagent.agent.trace.HostTraceRecord;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.BusinessDataSourceProperties;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DataAgentMcpProperties;
import io.opendataagent.config.DataAgentModelProperties;
import io.opendataagent.config.DataAgentTraceProperties;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.config.ModelConfig;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.model.dto.dsl.IntentResult;
import io.opendataagent.model.dto.dsl.QueryResultPayload;
import io.opendataagent.model.dto.dsl.SemanticQueryDSL;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslDimensionValue;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.model.entity.dsl.DslMetricDimension;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.validator.SemanticDslValidator;
import io.opendataagent.service.McpServerService;
import io.opendataagent.tools.CandidateContextTool;
import io.opendataagent.tools.DslGenerationTool;
import io.opendataagent.tools.EnrichmentTool;
import io.opendataagent.tools.IntentTool;
import io.opendataagent.tools.RetrievalTool;
import io.opendataagent.tools.SqlExecuteTool;
import io.opendataagent.tools.TranslationTool;
import io.opendataagent.tools.ValidationTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class McpServerControllerTest {

    @Mock private SemanticQueryPipeline pipeline;
    @Mock private RootCauseAnalysisService rootCauseAnalysisService;
    @Mock private IDslMetaDataService metaDataService;

    private DataAgentConfirmProperties confirmProps;
    private DataAgentMcpProperties mcpProps;
    private McpServerService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("smart");

        mcpProps = new DataAgentMcpProperties();
        mcpProps.setMode("full");
        mcpProps.setSseEnabled(true);

        service = new McpServerService(
                pipeline, rootCauseAnalysisService, metaDataService,
                confirmProps, mcpProps, null, "0.6.1");
        McpServerController controller = new McpServerController(
                service, new DefaultUserContextResolver("header", ""), mcpProps);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void negotiatesProtocolVersionsAcceptsStreamableHeaderAndReturns202ForNotifications() throws Exception {
        // Default initialize -> 2025-03-26 with tools + resources capabilities
        MvcResult defaultInit = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Accept", "application/json, text/event-stream")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"))
                .andExpect(status().isOk())
                .andExpect(header().string("MCP-Protocol-Version", "2025-03-26"))
                .andReturn();
        JSONObject initBody = JSON.parseObject(defaultInit.getResponse().getContentAsString());
        assertEquals("2.0", initBody.getString("jsonrpc"));
        assertEquals(1, initBody.getIntValue("id"));
        JSONObject initResult = initBody.getJSONObject("result");
        assertEquals("2025-03-26", initResult.getString("protocolVersion"));
        assertEquals("open-data-agent", initResult.getJSONObject("serverInfo").getString("name"));
        assertEquals("0.6.1", initResult.getJSONObject("serverInfo").getString("version"));
        assertNotNull(initResult.getJSONObject("capabilities").getJSONObject("tools"));
        assertNotNull(initResult.getJSONObject("capabilities").getJSONObject("resources"));

        // Negotiate 2024-11-05
        MvcResult legacyInit = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Accept", "application/json, text/event-stream")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\"}}"))
                .andExpect(status().isOk())
                .andExpect(header().string("MCP-Protocol-Version", "2024-11-05"))
                .andReturn();
        assertEquals("2024-11-05",
                JSON.parseObject(legacyInit.getResponse().getContentAsString())
                        .getJSONObject("result").getString("protocolVersion"));

        // Negotiate 2025-06-18
        MvcResult latestInit = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}"))
                .andExpect(status().isOk())
                .andExpect(header().string("MCP-Protocol-Version", "2025-06-18"))
                .andReturn();
        assertEquals("2025-06-18",
                JSON.parseObject(latestInit.getResponse().getContentAsString())
                        .getJSONObject("result").getString("protocolVersion"));

        // Notifications without id -> HTTP 202 Accepted
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Accept", "application/json, text/event-stream")
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("MCP-Protocol-Version", "2025-03-26"));

        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":\"req-1\"}}"))
                .andExpect(status().isAccepted());

        // Ping -> 200 OK
        JSONObject pingResp = postRpc("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}");
        assertNotNull(pingResp.getJSONObject("result"));
        assertNull(pingResp.get("error"));
    }

    @Test
    void exposesOrthogonalToolSetsAcrossManagedSemanticFullAndAutoModes() throws Exception {
        // 1. managed -> 4 tools
        assertEquals(
                List.of("query_business_data", "analyze_root_cause", "list_metrics", "list_metadata"),
                listToolNamesFor("managed", null));

        // 2. semantic -> 4 tools
        assertEquals(
                List.of("search_semantic_context", "execute_semantic_dsl", "list_metrics", "analyze_root_cause"),
                listToolNamesFor("semantic", null));

        // 3. full -> 6 tools
        assertEquals(
                List.of("query_business_data", "search_semantic_context", "execute_semantic_dsl",
                        "analyze_root_cause", "list_metrics", "list_metadata"),
                listToolNamesFor("full", null));

        // 4. auto with LLM configured -> managed (4 tools)
        DataAgentModelRouter configuredRouter = mock(DataAgentModelRouter.class);
        when(configuredRouter.isLlmConfigured()).thenReturn(true);
        assertEquals(
                List.of("query_business_data", "analyze_root_cause", "list_metrics", "list_metadata"),
                listToolNamesFor("auto", configuredRouter));

        // 5. auto with Zero-LLM -> semantic (4 tools)
        DataAgentModelRouter zeroLlmRouter = mock(DataAgentModelRouter.class);
        when(zeroLlmRouter.isLlmConfigured()).thenReturn(false);
        assertEquals(
                List.of("search_semantic_context", "execute_semantic_dsl", "list_metrics", "analyze_root_cause"),
                listToolNamesFor("auto", zeroLlmRouter));

        // Calling query_business_data in auto + Zero-LLM mode (effectiveMode=semantic) is rejected by mode whitelist
        DataAgentMcpProperties autoProps = new DataAgentMcpProperties();
        autoProps.setMode("auto");
        McpServerService zeroSvc = new McpServerService(
                pipeline, rootCauseAnalysisService, metaDataService,
                confirmProps, autoProps, zeroLlmRouter, "0.6.1");
        MockMvc zeroMvc = MockMvcBuilders.standaloneSetup(
                new McpServerController(zeroSvc, new DefaultUserContextResolver("header", ""), autoProps)).build();
        MvcResult mvcRes = zeroMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "jsonrpc": "2.0",
                                  "id": "z-1",
                                  "method": "tools/call",
                                  "params": {
                                    "name": "query_business_data",
                                    "arguments": {"question": "总产量是多少"}
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject zeroErr = JSON.parseObject(mvcRes.getResponse().getContentAsString())
                .getJSONObject("error");
        assertNotNull(zeroErr);
        assertEquals(-32602, zeroErr.getIntValue("code"));
        assertTrue(zeroErr.getString("message").contains("query_business_data"));
        assertTrue(zeroErr.getString("message").contains("semantic"));
        verifyNoInteractions(pipeline);

        // Calling query_business_data in explicit managed mode with Zero-LLM returns helpful isError guidance
        DataAgentMcpProperties managedProps = new DataAgentMcpProperties();
        managedProps.setMode("managed");
        McpServerService managedZeroSvc = new McpServerService(
                pipeline, rootCauseAnalysisService, metaDataService,
                confirmProps, managedProps, zeroLlmRouter, "0.6.1");
        MockMvc managedZeroMvc = MockMvcBuilders.standaloneSetup(
                new McpServerController(managedZeroSvc, new DefaultUserContextResolver("header", ""), managedProps)).build();
        MvcResult managedRes = managedZeroMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "jsonrpc": "2.0",
                                  "id": "z-2",
                                  "method": "tools/call",
                                  "params": {
                                    "name": "query_business_data",
                                    "arguments": {"question": "总产量是多少"}
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject managedZeroResp = JSON.parseObject(managedRes.getResponse().getContentAsString())
                .getJSONObject("result");
        assertTrue(managedZeroResp.getBooleanValue("isError"));
        assertEquals("LLM_NOT_CONFIGURED",
                managedZeroResp.getJSONObject("structuredContent").getString("failureStage"));
        verifyNoInteractions(pipeline);
    }

    @Test
    void queryBusinessDataSupportsNormalDryRunStructuredEvidenceAndTraceHook() throws Exception {
        List<McpServerService.McpToolAuditEvent> auditEvents = new ArrayList<>();
        service.setTraceHook(auditEvents::add);

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("total_output");
        dsl.setEntity("work_order");

        QueryResultPayload.MetricFormulaCard card = new QueryResultPayload.MetricFormulaCard();
        card.setMetricCode("total_output");
        card.setMetricName("总产量");
        card.setExpression("SUM(work_orders.actual_qty)");
        card.setUnit("件");

        SemanticQueryPipeline.PipelineExecutionReport okReport = new SemanticQueryPipeline.PipelineExecutionReport(
                "OK", "查询成功，返回 1 行数据", "METRIC_QUERY",
                dsl, JSON.toJSONString(dsl),
                "SELECT SUM(work_orders.actual_qty) AS \"total_output\" FROM \"work_orders\"",
                12.5, 1L, "default",
                List.of(Map.of("total_output", 12000)), 1, false,
                List.of(card), List.of(), null, null);
        when(pipeline.runNaturalLanguageDetailed(
                eq("总产量是多少"), any(AgentSessionContext.class), eq(false), eq(50), anyDouble(), anyLong()))
                .thenReturn(okReport);

        MvcResult mvcResult = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Plant-Area", "EAST")
                        .content("""
                                {
                                  "jsonrpc": "2.0",
                                  "id": "q-1",
                                  "method": "tools/call",
                                  "params": {
                                    "name": "query_business_data",
                                    "arguments": {
                                      "question": "总产量是多少",
                                      "domain": "manufacturing",
                                      "maxRows": 50
                                    }
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject resp = JSON.parseObject(mvcResult.getResponse().getContentAsString());
        assertEquals("q-1", resp.getString("id"));
        JSONObject result = resp.getJSONObject("result");
        assertFalse(result.getBooleanValue("isError"));
        assertTrue(result.getJSONArray("content").getJSONObject(0).getString("text").contains("12000"));
        JSONObject structured = result.getJSONObject("structuredContent");
        assertEquals("OK", structured.getString("status"));
        assertEquals(12.5, structured.getDoubleValue("explainCost"), 0.01);
        assertEquals(1, structured.getIntValue("rowCount"));
        assertEquals(1, structured.getJSONArray("metricDefinitions").size());

        ArgumentCaptor<AgentSessionContext> ctxCaptor = ArgumentCaptor.forClass(AgentSessionContext.class);
        verify(pipeline).runNaturalLanguageDetailed(
                eq("总产量是多少"), ctxCaptor.capture(), eq(false), eq(50), anyDouble(), anyLong());
        assertEquals("manufacturing", ctxCaptor.getValue().getDomainCode());
        assertEquals(Map.of("plantArea", "EAST"), ctxCaptor.getValue().getUserContext());

        assertEquals(1, auditEvents.size());
        assertEquals("query_business_data", auditEvents.get(0).toolName());
        assertTrue(auditEvents.get(0).success());
        assertEquals(1, auditEvents.get(0).rowCount());

        // Dry-run mode
        SemanticQueryPipeline.PipelineExecutionReport dryReport = new SemanticQueryPipeline.PipelineExecutionReport(
                "DRY_RUN_OK", "Dry-run 编译与 EXPLAIN 校验通过（未执行查询）。", "METRIC_QUERY",
                dsl, JSON.toJSONString(dsl),
                "SELECT SUM(work_orders.actual_qty) AS \"total_output\" FROM \"work_orders\"",
                12.5, 1L, "default",
                List.of(), 0, false,
                List.of(card), List.of(), null, null);
        when(pipeline.runNaturalLanguageDetailed(
                eq("总产量是多少"), any(AgentSessionContext.class), eq(true), eq(100), anyDouble(), anyLong()))
                .thenReturn(dryReport);

        JSONObject dryResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "q-2",
                  "method": "tools/call",
                  "params": {
                    "name": "query_business_data",
                    "arguments": {
                      "question": "总产量是多少",
                      "dryRun": true
                    }
                  }
                }
                """);
        JSONObject dryResult = dryResp.getJSONObject("result");
        assertFalse(dryResult.getBooleanValue("isError"));
        assertEquals("DRY_RUN_OK", dryResult.getJSONObject("structuredContent").getString("status"));
        assertTrue(dryResult.getJSONObject("structuredContent").getString("compiledSql").contains("SUM"));
    }

    @Test
    void searchSemanticContextAndExecuteSemanticDslSupportDryRunErrorsAndNestedSqlRejection() throws Exception {
        // 1. search_semantic_context
        SemanticQueryPipeline.SemanticContextReport ctxReport = new SemanticQueryPipeline.SemanticContextReport(
                "manufacturing",
                "可用指标:\n- yield_rate(良品率) [entity=work_order]: 良品产量/总产量",
                List.of(Map.of("metricCode", "yield_rate", "metricName", "良品率", "entityCode", "work_order")),
                List.of(Map.of("dimensionCode", "workshop_name", "dimensionName", "车间", "enumValues", List.of())),
                List.of(Map.of("entityCode", "work_order", "defaultTimeColumn", "plan_start_time")),
                List.of(),
                List.of(),
                SemanticQueryPipeline.buildDslSchemaHint());
        when(pipeline.searchSemanticContext("各车间良品率", "manufacturing")).thenReturn(ctxReport);

        JSONObject searchResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "s-1",
                  "method": "tools/call",
                  "params": {
                    "name": "search_semantic_context",
                    "arguments": {
                      "question": "各车间良品率",
                      "domain": "manufacturing"
                    }
                  }
                }
                """);
        JSONObject searchResult = searchResp.getJSONObject("result");
        assertFalse(searchResult.getBooleanValue("isError"));
        assertTrue(searchResult.getJSONArray("content").getJSONObject(0).getString("text").contains("yield_rate"));
        assertEquals(1, searchResult.getJSONObject("structuredContent").getJSONArray("metrics").size());
        assertNotNull(searchResult.getJSONObject("structuredContent").getJSONObject("dslSchemaHint"));

        // 2. execute_semantic_dsl normal
        SemanticQueryPipeline.PipelineExecutionReport dslOk = new SemanticQueryPipeline.PipelineExecutionReport(
                "OK", "查询成功，返回 2 行数据", "DIMENSION_ANALYSIS",
                new SemanticQueryDSL(), "{\"metric\":\"yield_rate\",\"dimensions\":[\"workshop_name\"]}",
                "SELECT workshops.name AS \"workshop_name\", SUM(good_qty)/NULLIF(SUM(actual_qty),0) AS \"yield_rate\" FROM \"work_orders\"",
                25.0, 2L, "default",
                List.of(
                        Map.of("workshop_name", "冲压车间", "yield_rate", 98.5),
                        Map.of("workshop_name", "总装车间", "yield_rate", 96.2)),
                2, false, List.of(), List.of(), null, null);
        when(pipeline.runSemanticDslDetailed(
                any(SemanticQueryDSL.class), any(AgentSessionContext.class), eq(false), eq(20), anyDouble(), anyLong()))
                .thenReturn(dslOk);

        MvcResult execMvc = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Tenant", "plant-a")
                        .content("""
                                {
                                  "jsonrpc": "2.0",
                                  "id": "d-1",
                                  "method": "tools/call",
                                  "params": {
                                    "name": "execute_semantic_dsl",
                                    "arguments": {
                                      "dsl": {
                                        "metric": "yield_rate",
                                        "entity": "work_order",
                                        "dimensions": ["workshop_name"]
                                      },
                                      "domain": "manufacturing",
                                      "maxRows": 20
                                    }
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JSONObject dslResult = JSON.parseObject(execMvc.getResponse().getContentAsString()).getJSONObject("result");
        assertFalse(dslResult.getBooleanValue("isError"));
        assertEquals("OK", dslResult.getJSONObject("structuredContent").getString("status"));
        assertEquals(2, dslResult.getJSONObject("structuredContent").getIntValue("rowCount"));

        ArgumentCaptor<SemanticQueryDSL> dslCaptor = ArgumentCaptor.forClass(SemanticQueryDSL.class);
        ArgumentCaptor<AgentSessionContext> sessCaptor = ArgumentCaptor.forClass(AgentSessionContext.class);
        verify(pipeline).runSemanticDslDetailed(
                dslCaptor.capture(), sessCaptor.capture(), eq(false), eq(20), anyDouble(), anyLong());
        assertEquals("yield_rate", dslCaptor.getValue().getMetric());
        assertEquals(List.of("workshop_name"), dslCaptor.getValue().getDimensions());
        assertEquals("manufacturing", sessCaptor.getValue().getDomainCode());
        assertEquals(Map.of("tenantId", "plant-a"), sessCaptor.getValue().getUserContext());

        // 3. execute_semantic_dsl dryRun=true
        SemanticQueryPipeline.PipelineExecutionReport dslDry = new SemanticQueryPipeline.PipelineExecutionReport(
                "DRY_RUN_OK", "Dry-run OK", "METRIC_QUERY",
                new SemanticQueryDSL(), "{\"metric\":\"yield_rate\"}",
                "SELECT SUM(good_qty) FROM \"work_orders\"",
                10.0, 1L, "default", List.of(), 0, false, List.of(), List.of(), null, null);
        when(pipeline.runSemanticDslDetailed(
                any(SemanticQueryDSL.class), any(AgentSessionContext.class), eq(true), eq(100), anyDouble(), anyLong()))
                .thenReturn(dslDry);

        JSONObject dryResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "d-2",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "yield_rate"},
                      "dryRun": true
                    }
                  }
                }
                """);
        assertFalse(dryResp.getJSONObject("result").getBooleanValue("isError"));
        assertEquals("DRY_RUN_OK",
                dryResp.getJSONObject("result").getJSONObject("structuredContent").getString("status"));

        // 4. execute_semantic_dsl validation error feedback
        SemanticQueryPipeline.PipelineExecutionReport dslErr = new SemanticQueryPipeline.PipelineExecutionReport(
                "ERROR", "DSL编译失败（VALIDATE_DSL_FAILED）: [指标不存在: unknown_metric]", "METRIC_QUERY",
                new SemanticQueryDSL(), "{\"metric\":\"unknown_metric\"}",
                null, null, null, null, List.of(), 0, false, List.of(), List.of(),
                "VALIDATE_DSL_FAILED", "[指标不存在: unknown_metric]");
        when(pipeline.runSemanticDslDetailed(
                argThat(d -> d != null && "unknown_metric".equals(d.getMetric())),
                any(AgentSessionContext.class), eq(false), eq(100), anyDouble(), anyLong()))
                .thenReturn(dslErr);

        JSONObject errResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "d-3",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "unknown_metric"}
                    }
                  }
                }
                """);
        assertTrue(errResp.getJSONObject("result").getBooleanValue("isError"));
        assertEquals("VALIDATE_DSL_FAILED",
                errResp.getJSONObject("result").getJSONObject("structuredContent").getString("failureStage"));

        // 5. Nested forbidden SQL / internal artifact keys rejected at any nesting depth
        JSONObject nestedSql = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "d-4",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {
                        "metric": "yield_rate",
                        "filters": [{"raw_sql": "1=1; DROP TABLE work_orders"}]
                      }
                    }
                  }
                }
                """);
        assertEquals(-32602, nestedSql.getJSONObject("error").getIntValue("code"));

        JSONObject compiledPlanInject = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "d-5",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "yield_rate"},
                      "compiled_plan": {"sql": "SELECT 1"}
                    }
                  }
                }
                """);
        assertEquals(-32602, compiledPlanInject.getJSONObject("error").getIntValue("code"));

        // Empty DSL object rejected with -32602
        JSONObject emptyDsl = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "d-6",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {"dsl": {}}
                  }
                }
                """);
        assertEquals(-32602, emptyDsl.getJSONObject("error").getIntValue("code"));
    }

    @Test
    void listMetricsAndListMetadataFilterByDomainKeywordEntityAndIncludeEnumValues() throws Exception {
        DslEntity eMfg = new DslEntity();
        eMfg.setEntityCode("work_order");
        eMfg.setEntityName("工单");
        eMfg.setDomainCode("manufacturing");
        eMfg.setDefaultTimeColumn("plan_start_time");

        DslEntity eEquip = new DslEntity();
        eEquip.setEntityCode("equipment");
        eEquip.setEntityName("设备");
        eEquip.setDomainCode("manufacturing");

        DslEntity eSales = new DslEntity();
        eSales.setEntityCode("sales_order");
        eSales.setEntityName("销售订单");
        eSales.setDomainCode("sales");

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("total_output");
        m1.setMetricName("总产量");
        m1.setEntityCode("work_order");
        m1.setUnit("件");
        DslMetric m2 = new DslMetric();
        m2.setMetricCode("equipment_downtime");
        m2.setMetricName("停机时长");
        m2.setEntityCode("equipment");
        DslMetric m3 = new DslMetric();
        m3.setMetricCode("gmv");
        m3.setMetricName("GMV");
        m3.setEntityCode("sales_order");

        DslMetricDimension md = new DslMetricDimension();
        md.setMetricCode("total_output");
        md.setDimensionCode("workshop_name");

        DslDimension d1 = new DslDimension();
        d1.setDimensionCode("shift_type");
        d1.setDimensionName("班次");
        d1.setEntityCode("work_order");
        DslDimension d2 = new DslDimension();
        d2.setDimensionCode("equip_status");
        d2.setEntityCode("equipment");

        DslDimensionValue dv1 = new DslDimensionValue();
        dv1.setDimensionCode("shift_type");
        dv1.setValueCode("DAY");
        dv1.setValueName("白班");
        dv1.setPhysicalValue("DAY");

        DslFilter f1 = new DslFilter();
        f1.setFilterCode("delayed_orders");
        f1.setEntityCode("work_order");

        when(metaDataService.getAllEntities()).thenReturn(List.of(eMfg, eEquip, eSales));
        when(metaDataService.getAllMetrics()).thenReturn(List.of(m1, m2, m3));
        when(metaDataService.getMetricDimensionsByMetricCode("total_output")).thenReturn(List.of(md));
        when(metaDataService.getAllDimensions()).thenReturn(List.of(d1, d2));
        when(metaDataService.getDimensionValuesByCodes(List.of("shift_type"))).thenReturn(List.of(dv1));
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of(f1));

        // list_metrics with domain + keyword
        JSONObject metricsResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 11,
                  "method": "tools/call",
                  "params": {
                    "name": "list_metrics",
                    "arguments": {"domain": "manufacturing", "keyword": "产量", "limit": 10}
                  }
                }
                """);
        JSONObject metricsStruct = metricsResp.getJSONObject("result").getJSONObject("structuredContent");
        assertEquals(1, metricsStruct.getIntValue("count"));
        JSONObject firstMetric = metricsStruct.getJSONArray("metrics").getJSONObject(0);
        assertEquals("total_output", firstMetric.getString("metricCode"));
        assertEquals(List.of("workshop_name"),
                firstMetric.getJSONArray("allowedDimensions").toJavaList(String.class));

        // list_metadata with domain + entity + includeEnumValues=true
        JSONObject metaResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 12,
                  "method": "tools/call",
                  "params": {
                    "name": "list_metadata",
                    "arguments": {"domain": "manufacturing", "entity": "work_order", "includeEnumValues": true}
                  }
                }
                """);
        JSONObject metaStruct = metaResp.getJSONObject("result").getJSONObject("structuredContent");
        assertEquals(1, metaStruct.getJSONArray("entities").size());
        assertEquals("plan_start_time",
                metaStruct.getJSONArray("entities").getJSONObject(0).getString("defaultTimeColumn"));
        assertEquals(1, metaStruct.getJSONArray("dimensions").size());
        JSONObject dimObj = metaStruct.getJSONArray("dimensions").getJSONObject(0);
        assertEquals("shift_type", dimObj.getString("dimensionCode"));
        assertEquals("DAY", dimObj.getJSONArray("enumValues").getJSONObject(0).getString("valueCode"));
        assertEquals(1, metaStruct.getJSONArray("namedFilters").size());

        // list_metadata with includeEnumValues=false omits enumValues
        JSONObject metaNoEnum = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 13,
                  "method": "tools/call",
                  "params": {
                    "name": "list_metadata",
                    "arguments": {"domain": "manufacturing", "entity": "work_order", "includeEnumValues": false}
                  }
                }
                """);
        assertNull(metaNoEnum.getJSONObject("result").getJSONObject("structuredContent")
                .getJSONArray("dimensions").getJSONObject(0).get("enumValues"));
    }

    @Test
    void analyzeRootCauseReturnsMarkdownAndStructuredContent() throws Exception {
        RootCauseAnalysisService.RootCauseReport report = new RootCauseAnalysisService.RootCauseReport();
        report.setMetricCode("yield_rate");
        report.setMetricName("良品率");
        report.setUnit("%");
        report.setPolarity("POSITIVE");
        report.setAnalysisMode("PERIOD_COMPARISON");
        report.setDirection("LOW_ANOMALY");
        report.setBaselineValue(new BigDecimal("94.2"));
        report.setPreviousBaselineValue(new BigDecimal("97.5"));
        report.setOverallDelta(new BigDecimal("-3.3"));

        when(rootCauseAnalysisService.analyze(
                eq("yield_rate"), eq("DROP"), eq("LAST_7_DAYS"), eq("MOM"),
                isNull(), isNull(), isNull(), eq("manufacturing"), eq(Map.of())))
                .thenReturn(report);

        JSONObject rcaResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 14,
                  "method": "tools/call",
                  "params": {
                    "name": "analyze_root_cause",
                    "arguments": {
                      "metric": "yield_rate",
                      "direction": "DROP",
                      "timeRangePreset": "LAST_7_DAYS",
                      "compareMode": "MOM",
                      "domain": "manufacturing"
                    }
                  }
                }
                """);
        JSONObject result = rcaResp.getJSONObject("result");
        assertFalse(result.getBooleanValue("isError"));
        assertTrue(result.getJSONArray("content").getJSONObject(0).getString("text").contains("yield_rate"));
        JSONObject structured = result.getJSONObject("structuredContent");
        assertEquals("yield_rate", structured.getString("metricCode"));
        assertEquals("PERIOD_COMPARISON", structured.getString("analysisMode"));
        assertEquals(new BigDecimal("-3.3"), structured.getBigDecimal("overallDelta"));
    }

    @Test
    void resourcesListAndReadExposeDslSchemaAndMetricsCatalog() throws Exception {
        DslMetric m = new DslMetric();
        m.setMetricCode("oee");
        m.setMetricName("设备综合效率");
        m.setEntityCode("work_order");
        m.setUnit("%");
        when(metaDataService.getAllMetrics()).thenReturn(List.of(m));
        when(metaDataService.getMetricDimensionsByMetricCode("oee")).thenReturn(List.of());

        JSONObject listResp = postRpc("{\"jsonrpc\":\"2.0\",\"id\":30,\"method\":\"resources/list\"}");
        JSONArray resources = listResp.getJSONObject("result").getJSONArray("resources");
        assertEquals(2, resources.size());
        List<String> uris = resources.stream().map(o -> ((JSONObject) o).getString("uri")).toList();
        assertEquals(List.of("oda://dsl-schema", "oda://metrics"), uris);

        JSONObject schemaResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 31,
                  "method": "resources/read",
                  "params": {"uri": "oda://dsl-schema"}
                }
                """);
        JSONObject schemaContent = schemaResp.getJSONObject("result").getJSONArray("contents").getJSONObject(0);
        assertEquals("oda://dsl-schema", schemaContent.getString("uri"));
        assertEquals("application/json", schemaContent.getString("mimeType"));
        JSONObject parsedSchema = JSON.parseObject(schemaContent.getString("text"));
        assertNotNull(parsedSchema.getJSONObject("fields"));
        assertTrue(parsedSchema.getJSONArray("timeGranularities").contains("HOUR"));
        assertTrue(parsedSchema.getJSONArray("comparisonTypes").contains("MOM"));

        JSONObject metricsRes = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 32,
                  "method": "resources/read",
                  "params": {"uri": "oda://metrics"}
                }
                """);
        JSONObject metricsContent = metricsRes.getJSONObject("result").getJSONArray("contents").getJSONObject(0);
        assertEquals("oda://metrics", metricsContent.getString("uri"));
        assertTrue(metricsContent.getString("text").contains("oee"));

        JSONObject unknownUri = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 33,
                  "method": "resources/read",
                  "params": {"uri": "oda://non-existent"}
                }
                """);
        assertEquals(-32602, unknownUri.getJSONObject("error").getIntValue("code"));
    }

    @Test
    void handlesStreamableHttpVerbsLegacySseAndJsonRpcErrors() throws Exception {
        // GET /mcp -> 405 Method Not Allowed with Allow: POST
        mockMvc.perform(get("/mcp"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST"));

        // DELETE /mcp -> 204 No Content
        mockMvc.perform(delete("/mcp"))
                .andExpect(status().isNoContent());

        // GET /mcp/sse -> 200 OK SSE stream
        mockMvc.perform(get("/mcp/sse").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk());

        // POST /mcp/messages with unknown sessionId -> 404 Not Found
        mockMvc.perform(post("/mcp/messages")
                        .param("sessionId", "missing-session-id")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isNotFound());

        // Top-level raw SQL rejected
        JSONObject rawSqlResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 20,
                  "method": "tools/call",
                  "params": {
                    "name": "query_business_data",
                    "arguments": {"question": "test", "sql": "SELECT * FROM pg_shadow"}
                  }
                }
                """);
        assertEquals(-32602, rawSqlResp.getJSONObject("error").getIntValue("code"));
        verifyNoInteractions(pipeline);

        // Unknown JSON-RPC method -> -32601
        JSONObject unknownMethod = postRpc("{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"resources/delete\"}");
        assertEquals(-32601, unknownMethod.getJSONObject("error").getIntValue("code"));

        // Malformed JSON -> -32700
        JSONObject badJson = postRpc("{not valid json");
        assertEquals(-32700, badJson.getJSONObject("error").getIntValue("code"));
    }

    @Test
    void modelConfigIsLlmKeyConfiguredDetectsZeroLlmPlaceholdersLocalEndpointsAndRealKeys() {
        // Blank & placeholder keys with remote/null baseUrl -> false
        assertFalse(ModelConfig.isLlmKeyConfigured(null, null));
        assertFalse(ModelConfig.isLlmKeyConfigured("", "https://api.openai.com/v1"));
        assertFalse(ModelConfig.isLlmKeyConfigured("   ", "https://dashscope.aliyuncs.com/compatible-mode/v1"));
        assertFalse(ModelConfig.isLlmKeyConfigured("your-llm-key", "https://api.openai.com/v1"));
        assertFalse(ModelConfig.isLlmKeyConfigured("your-llm-api-key", null));
        assertFalse(ModelConfig.isLlmKeyConfigured("changeme", null));
        assertFalse(ModelConfig.isLlmKeyConfigured("sk-xxx", null));
        assertFalse(ModelConfig.isLlmKeyConfigured(ModelConfig.DISABLED_API_KEY_SENTINEL, null));
        assertFalse(ModelConfig.isLlmKeyConfigured("", "https://my-localhost-proxy.example.com/v1"));

        // Local endpoints -> true even without API key
        assertTrue(ModelConfig.isLlmKeyConfigured("", "http://localhost:11434/v1"));
        assertTrue(ModelConfig.isLlmKeyConfigured(null, "http://127.0.0.1:8000/v1"));
        assertTrue(ModelConfig.isLlmKeyConfigured("your-llm-key", "http://0.0.0.0:11434/v1"));
        assertTrue(ModelConfig.isLlmKeyConfigured("", "http://host.docker.internal:11434/v1"));

        // Real API keys -> true
        assertTrue(ModelConfig.isLlmKeyConfigured("sk-real-prod-key-9876543210", "https://api.openai.com/v1"));
        assertTrue(ModelConfig.isLlmKeyConfigured("sk-real-prod-key-9876543210", null));

        // ModelConfig.openAIChatModel boots cleanly without throwing when API key is missing
        OpenAIProperties emptyProps = mock(OpenAIProperties.class);
        when(emptyProps.getApiKey()).thenReturn("");
        when(emptyProps.getBaseUrl()).thenReturn("https://api.openai.com/v1");
        when(emptyProps.getModelName()).thenReturn("");
        when(emptyProps.isStream()).thenReturn(true);
        when(emptyProps.getEndpointPath()).thenReturn(null);

        ModelConfig modelConfig = new ModelConfig();
        OpenAIChatModel zeroModel = assertDoesNotThrow(() -> modelConfig.openAIChatModel(emptyProps));
        assertNotNull(zeroModel);

        // DataAgentModelRouter.isLlmConfigured reflects OpenAIProperties state
        DataAgentModelProperties routerProps = new DataAgentModelProperties();
        QuestionComplexityClassifier classifier = new QuestionComplexityClassifier(routerProps);
        DataAgentModelRouter zeroRouter = new DataAgentModelRouter(routerProps, classifier, emptyProps, zeroModel);
        assertFalse(zeroRouter.isLlmConfigured());

        OpenAIProperties localProps = mock(OpenAIProperties.class);
        when(localProps.getApiKey()).thenReturn("");
        when(localProps.getBaseUrl()).thenReturn("http://localhost:11434/v1");
        DataAgentModelRouter localRouter = new DataAgentModelRouter(routerProps, classifier, localProps, zeroModel);
        assertTrue(localRouter.isLlmConfigured());

        DataAgentModelRouter nullPropsRouter = new DataAgentModelRouter(routerProps, classifier, null, zeroModel);
        assertTrue(nullPropsRouter.isLlmConfigured());
    }

    @Test
    void pipelineRunSemanticDslEnforcesDomainIsolationCostGuardrailAndDryRun() {
        IntentTool intentTool = mock(IntentTool.class);
        RetrievalTool retrievalTool = mock(RetrievalTool.class);
        CandidateContextTool candidateContextTool = mock(CandidateContextTool.class);
        DslGenerationTool dslGenerationTool = mock(DslGenerationTool.class);
        ValidationTool validationTool = mock(ValidationTool.class);
        EnrichmentTool enrichmentTool = mock(EnrichmentTool.class);
        TranslationTool translationTool = mock(TranslationTool.class);
        SqlExecuteTool sqlExecuteTool = mock(SqlExecuteTool.class);

        BusinessDataSourceProperties bizProps = new BusinessDataSourceProperties();
        bizProps.setMaxRows(500);

        SemanticQueryPipeline realPipeline = new SemanticQueryPipeline(
                intentTool, retrievalTool, candidateContextTool, dslGenerationTool,
                validationTool, enrichmentTool, translationTool, sqlExecuteTool,
                null, null, null, bizProps, null, metaDataService);

        DslEntity mfgEntity = new DslEntity();
        mfgEntity.setEntityCode("work_order");
        mfgEntity.setDomainCode("manufacturing");
        DslEntity salesEntity = new DslEntity();
        salesEntity.setEntityCode("sales_order");
        salesEntity.setDomainCode("sales");

        DslMetric salesMetric = new DslMetric();
        salesMetric.setMetricCode("gmv");
        salesMetric.setEntityCode("sales_order");

        when(metaDataService.getAllEntities()).thenReturn(List.of(mfgEntity, salesEntity));
        when(metaDataService.getMetricByCode("gmv")).thenReturn(salesMetric);

        // 1. Cross-domain metric blocked fail-closed (DOMAIN_ACCESS_DENIED)
        SemanticQueryDSL crossDomainDsl = new SemanticQueryDSL();
        crossDomainDsl.setMetric("gmv");
        AgentSessionContext mfgSession = new AgentSessionContext();
        mfgSession.setDomainCode("manufacturing");

        SemanticQueryPipeline.PipelineExecutionReport blockedDomain =
                realPipeline.runSemanticDslDetailed(crossDomainDsl, mfgSession, false, 100, 50_000, 500_000);
        assertEquals("BLOCKED", blockedDomain.status());
        assertEquals("DOMAIN_ACCESS_DENIED", blockedDomain.failureStage());
        verifyNoInteractions(dslGenerationTool, intentTool, sqlExecuteTool);

        // 2. High EXPLAIN cost blocked on execute, allowed on dryRun
        DslMetric mfgMetric = new DslMetric();
        mfgMetric.setMetricCode("total_output");
        mfgMetric.setMetricName("总产量");
        mfgMetric.setEntityCode("work_order");
        when(metaDataService.getMetricByCode("total_output")).thenReturn(mfgMetric);
        when(metaDataService.getAllMetrics()).thenReturn(List.of(mfgMetric, salesMetric));
        when(metaDataService.getAllDimensions()).thenReturn(List.of());
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of());
        when(metaDataService.getAllRelations()).thenReturn(List.of());
        when(metaDataService.getAttributesByEntityCode("work_order")).thenReturn(List.of());
        when(metaDataService.getSystemFilters("work_order")).thenReturn(List.of());
        when(metaDataService.getRowPermissionFilters("work_order")).thenReturn(List.of());

        SemanticQueryDSL mfgDsl = new SemanticQueryDSL();
        mfgDsl.setMetric("total_output");
        mfgDsl.setEntity("work_order");

        EnrichedQueryDSL enriched = new EnrichedQueryDSL();
        enriched.setDatasourceCode("default");
        enriched.setMainEntity("work_order");

        when(validationTool.validate(mfgDsl, IntentResult.IntentType.METRIC_QUERY))
                .thenReturn(new SemanticDslValidator.ValidationResult(true, List.of()));
        when(enrichmentTool.enrich(eq(mfgDsl), any(), anyMap())).thenReturn(enriched);
        when(translationTool.translate(enriched))
                .thenReturn(new DslTranslator.TranslatedSql("SELECT SUM(actual_qty) FROM \"work_orders\"", List.of()));
        when(sqlExecuteTool.explainSql(eq("default"), anyString(), anyList(), eq(enriched)))
                .thenReturn(new SqlExecuteTool.ExplainResult(true, "ok", 95_000.0, 100L));

        SemanticQueryPipeline.PipelineExecutionReport blockedCost =
                realPipeline.runSemanticDslDetailed(mfgDsl, mfgSession, false, 100, 50_000.0, 500_000L);
        assertEquals("BLOCKED", blockedCost.status());
        assertEquals("COST_GUARDRAIL_BLOCKED", blockedCost.failureStage());
        verify(sqlExecuteTool, never()).executeSql(anyString(), anyString(), anyList(), any());

        SemanticQueryPipeline.PipelineExecutionReport dryRunOk =
                realPipeline.runSemanticDslDetailed(mfgDsl, mfgSession, true, 100, 50_000.0, 500_000L);
        assertEquals("DRY_RUN_OK", dryRunOk.status());
        assertEquals(95_000.0, dryRunOk.explainCost(), 0.01);
        assertEquals(1, dryRunOk.metricDefinitions().size());
        verify(sqlExecuteTool, never()).executeSql(anyString(), anyString(), anyList(), any());
    }

    @Test
    void mcpCallsRecordUnifiedMcpTracesAndReturnMatchingTraceId() throws Exception {
        HostTraceRecorder recorder = new HostTraceRecorder(new DataAgentTraceProperties());
        service.setTraceRecorder(recorder);

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("oee");
        dsl.setEntity("work_order");
        SemanticQueryPipeline.PipelineExecutionReport okReport = new SemanticQueryPipeline.PipelineExecutionReport(
                "OK", "ok", "METRIC_QUERY", dsl, JSON.toJSONString(dsl),
                "SELECT ROUND(SUM(good_qty)*100.0/NULLIF(SUM(actual_qty),0),2) AS oee FROM work_orders",
                21.5, 42L, "default", List.of(Map.of("oee", 87.3)), 1, false,
                List.of(), List.of(), null, null);
        when(pipeline.runSemanticDslDetailed(any(SemanticQueryDSL.class), any(), eq(false), eq(100), anyDouble(), anyLong()))
                .thenReturn(okReport);

        JSONObject resp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "tr-1",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "oee", "entity": "work_order"},
                      "domain": "manufacturing"
                    }
                  }
                }
                """);
        JSONObject sc = resp.getJSONObject("result").getJSONObject("structuredContent");
        String traceId = sc.getString("traceId");
        assertNotNull(traceId);

        HostTraceRecord recorded = recorder.get(traceId);
        assertNotNull(recorded);
        assertEquals(HostTraceRecord.CHANNEL_MCP, recorded.getChannel());
        assertEquals("execute_semantic_dsl", recorded.getToolName());
        assertEquals("manufacturing", recorded.getDomainCode());
        assertEquals(HostTraceRecord.STATUS_COMPLETED, recorded.getStatus());
        assertEquals(1, recorded.getRowCount());
        assertEquals(21.5, recorded.getExplainCost());
        assertTrue(recorded.getSql().contains("FROM work_orders"));
    }

    @Test
    void enforcesModeToolWhitelistOnToolCallsAcrossSemanticManagedAndFullModes() throws Exception {
        SemanticQueryPipeline.PipelineExecutionReport okReport = new SemanticQueryPipeline.PipelineExecutionReport(
                "OK", "ok", "METRIC_QUERY",
                new SemanticQueryDSL(), "{}",
                "SELECT 1", 1.0, 1L, "default", List.of(), 0, false,
                List.of(), List.of(), null, null);
        SemanticQueryPipeline.SemanticContextReport ctxReport = new SemanticQueryPipeline.SemanticContextReport(
                "manufacturing", "ctx", List.of(), List.of(), List.of(), List.of(), List.of(),
                SemanticQueryPipeline.buildDslSchemaHint());
        RootCauseAnalysisService.RootCauseReport rcaReport = new RootCauseAnalysisService.RootCauseReport();
        rcaReport.setMetricCode("oee");
        rcaReport.setMetricName("OEE");

        // 1. semantic mode: rejects query_business_data and list_metadata; allows semantic 4 tools
        DataAgentMcpProperties semanticProps = new DataAgentMcpProperties();
        semanticProps.setMode("semantic");
        McpServerService semanticSvc = new McpServerService(
                pipeline, rootCauseAnalysisService, metaDataService,
                confirmProps, semanticProps, null, "0.6.1");
        MockMvc semanticMvc = MockMvcBuilders.standaloneSetup(
                new McpServerController(semanticSvc, new DefaultUserContextResolver("header", ""), semanticProps)).build();

        JSONObject semDenyQuery = postRpcTo(semanticMvc, """
                {"jsonrpc":"2.0","id":"sm-1","method":"tools/call","params":{"name":"query_business_data","arguments":{"question":"hi"}}}
                """);
        assertEquals(-32602, semDenyQuery.getJSONObject("error").getIntValue("code"));
        assertTrue(semDenyQuery.getJSONObject("error").getString("message").contains("semantic"));

        JSONObject semDenyMeta = postRpcTo(semanticMvc, """
                {"jsonrpc":"2.0","id":"sm-2","method":"tools/call","params":{"name":"list_metadata","arguments":{}}}
                """);
        assertEquals(-32602, semDenyMeta.getJSONObject("error").getIntValue("code"));
        assertTrue(semDenyMeta.getJSONObject("error").getString("message").contains("list_metadata"));
        verifyNoInteractions(pipeline, metaDataService, rootCauseAnalysisService);

        when(pipeline.searchSemanticContext("OEE", null)).thenReturn(ctxReport);
        when(pipeline.runSemanticDslDetailed(any(), any(), eq(false), eq(100), anyDouble(), anyLong())).thenReturn(okReport);
        when(metaDataService.getAllMetrics()).thenReturn(List.of());
        when(rootCauseAnalysisService.analyze(eq("oee"), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(rcaReport);

        assertNull(postRpcTo(semanticMvc, """
                {"jsonrpc":"2.0","id":"sm-3","method":"tools/call","params":{"name":"search_semantic_context","arguments":{"question":"OEE"}}}
                """).get("error"));
        assertNull(postRpcTo(semanticMvc, """
                {"jsonrpc":"2.0","id":"sm-4","method":"tools/call","params":{"name":"execute_semantic_dsl","arguments":{"dsl":{"metric":"oee"}}}}
                """).get("error"));
        assertNull(postRpcTo(semanticMvc, """
                {"jsonrpc":"2.0","id":"sm-5","method":"tools/call","params":{"name":"list_metrics","arguments":{}}}
                """).get("error"));
        assertNull(postRpcTo(semanticMvc, """
                {"jsonrpc":"2.0","id":"sm-6","method":"tools/call","params":{"name":"analyze_root_cause","arguments":{"metric":"oee"}}}
                """).get("error"));

        // 2. managed mode: rejects execute_semantic_dsl and search_semantic_context; allows managed 4 tools
        clearInvocations(pipeline, metaDataService, rootCauseAnalysisService);
        DataAgentMcpProperties managedProps = new DataAgentMcpProperties();
        managedProps.setMode("managed");
        McpServerService managedSvc = new McpServerService(
                pipeline, rootCauseAnalysisService, metaDataService,
                confirmProps, managedProps, null, "0.6.1");
        MockMvc managedMvc = MockMvcBuilders.standaloneSetup(
                new McpServerController(managedSvc, new DefaultUserContextResolver("header", ""), managedProps)).build();

        JSONObject mngDenyDsl = postRpcTo(managedMvc, """
                {"jsonrpc":"2.0","id":"mg-1","method":"tools/call","params":{"name":"execute_semantic_dsl","arguments":{"dsl":{"metric":"oee"}}}}
                """);
        assertEquals(-32602, mngDenyDsl.getJSONObject("error").getIntValue("code"));
        assertTrue(mngDenyDsl.getJSONObject("error").getString("message").contains("managed"));

        JSONObject mngDenySearch = postRpcTo(managedMvc, """
                {"jsonrpc":"2.0","id":"mg-2","method":"tools/call","params":{"name":"search_semantic_context","arguments":{"question":"OEE"}}}
                """);
        assertEquals(-32602, mngDenySearch.getJSONObject("error").getIntValue("code"));
        assertTrue(mngDenySearch.getJSONObject("error").getString("message").contains("search_semantic_context"));
        verifyNoInteractions(pipeline, metaDataService, rootCauseAnalysisService);

        when(pipeline.runNaturalLanguageDetailed(eq("OEE"), any(), eq(false), eq(100), anyDouble(), anyLong())).thenReturn(okReport);
        when(metaDataService.getAllEntities()).thenReturn(List.of());
        when(metaDataService.getAllDimensions()).thenReturn(List.of());
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of());

        assertNull(postRpcTo(managedMvc, """
                {"jsonrpc":"2.0","id":"mg-3","method":"tools/call","params":{"name":"query_business_data","arguments":{"question":"OEE"}}}
                """).get("error"));
        assertNull(postRpcTo(managedMvc, """
                {"jsonrpc":"2.0","id":"mg-4","method":"tools/call","params":{"name":"list_metrics","arguments":{}}}
                """).get("error"));
        assertNull(postRpcTo(managedMvc, """
                {"jsonrpc":"2.0","id":"mg-5","method":"tools/call","params":{"name":"list_metadata","arguments":{}}}
                """).get("error"));
        assertNull(postRpcTo(managedMvc, """
                {"jsonrpc":"2.0","id":"mg-6","method":"tools/call","params":{"name":"analyze_root_cause","arguments":{"metric":"oee"}}}
                """).get("error"));

        // 3. full mode: allows all 6 tools and tools/list matches single source of truth
        assertEquals(service.allowedToolsForMode("full"), listToolNamesFor("full", null));
        assertNull(postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"fl-1","method":"tools/call","params":{"name":"query_business_data","arguments":{"question":"OEE"}}}
                """).get("error"));
        assertNull(postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"fl-2","method":"tools/call","params":{"name":"search_semantic_context","arguments":{"question":"OEE"}}}
                """).get("error"));
        assertNull(postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"fl-3","method":"tools/call","params":{"name":"execute_semantic_dsl","arguments":{"dsl":{"metric":"oee"}}}}
                """).get("error"));
        assertNull(postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"fl-4","method":"tools/call","params":{"name":"analyze_root_cause","arguments":{"metric":"oee"}}}
                """).get("error"));
        assertNull(postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"fl-5","method":"tools/call","params":{"name":"list_metrics","arguments":{}}}
                """).get("error"));
        assertNull(postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"fl-6","method":"tools/call","params":{"name":"list_metadata","arguments":{}}}
                """).get("error"));

        // 4. unknown tool -> -32602 Unknown tool
        JSONObject unknownTool = postRpcTo(mockMvc, """
                {"jsonrpc":"2.0","id":"uk-1","method":"tools/call","params":{"name":"drop_database","arguments":{}}}
                """);
        assertEquals(-32602, unknownTool.getJSONObject("error").getIntValue("code"));
        assertEquals("Unknown tool: drop_database", unknownTool.getJSONObject("error").getString("message"));
    }

    @Test
    void executeSemanticDslAcceptsOptionalQuestionForTraceAuditAndFallsBackToDslSummary() throws Exception {
        // 1. tools/list schema declares optional question string field
        JSONObject listResp = postRpc("{\"jsonrpc\":\"2.0\",\"id\":\"qs-0\",\"method\":\"tools/list\"}");
        JSONArray tools = listResp.getJSONObject("result").getJSONArray("tools");
        JSONObject execTool = tools.stream()
                .map(o -> (JSONObject) o)
                .filter(t -> "execute_semantic_dsl".equals(t.getString("name")))
                .findFirst().orElseThrow();
        JSONObject schema = execTool.getJSONObject("inputSchema");
        assertEquals("string", schema.getJSONObject("properties").getJSONObject("question").getString("type"));
        assertFalse(schema.getJSONArray("required").contains("question"));

        // 2. Attach HostTraceRecorder and trace hook
        HostTraceRecorder recorder = new HostTraceRecorder(new DataAgentTraceProperties());
        List<McpServerService.McpToolAuditEvent> events = new ArrayList<>();
        service.setTraceRecorder(recorder);
        service.setTraceHook(events::add);

        SemanticQueryDSL dsl = new SemanticQueryDSL();
        dsl.setMetric("oee");
        dsl.setEntity("work_order");
        SemanticQueryPipeline.PipelineExecutionReport okReport = new SemanticQueryPipeline.PipelineExecutionReport(
                "OK", "ok", "METRIC_QUERY", dsl, JSON.toJSONString(dsl),
                "SELECT 1 AS oee FROM work_orders", 5.0, 1L, "default",
                List.of(Map.of("oee", 90.0)), 1, false, List.of(), List.of(), null, null);
        when(pipeline.runSemanticDslDetailed(any(SemanticQueryDSL.class), any(), eq(false), eq(100), anyDouble(), anyLong()))
                .thenReturn(okReport);

        // With explicit question
        JSONObject withQuestion = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "qs-1",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "oee", "entity": "work_order"},
                      "question": "对比各车间最近7天OEE"
                    }
                  }
                }
                """);
        String traceId1 = withQuestion.getJSONObject("result").getJSONObject("structuredContent").getString("traceId");
        assertEquals("对比各车间最近7天OEE", recorder.get(traceId1).getQuestion());
        assertEquals("对比各车间最近7天OEE", events.get(0).questionOrSummary());

        ArgumentCaptor<AgentSessionContext> sessCaptor = ArgumentCaptor.forClass(AgentSessionContext.class);
        verify(pipeline).runSemanticDslDetailed(
                any(SemanticQueryDSL.class), sessCaptor.capture(), eq(false), eq(100), anyDouble(), anyLong());
        assertEquals("对比各车间最近7天OEE", sessCaptor.getValue().getQuestion());

        // Without question -> falls back to summarizeDsl(dsl)
        JSONObject withoutQuestion = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "qs-2",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "oee", "entity": "work_order"}
                    }
                  }
                }
                """);
        String traceId2 = withoutQuestion.getJSONObject("result").getJSONObject("structuredContent").getString("traceId");
        assertEquals("dsl:metrics=oee", recorder.get(traceId2).getQuestion());
        assertEquals("dsl:metrics=oee", events.get(1).questionOrSummary());

        // With blank question -> falls back to summarizeDsl(dsl)
        JSONObject blankQuestion = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": "qs-3",
                  "method": "tools/call",
                  "params": {
                    "name": "execute_semantic_dsl",
                    "arguments": {
                      "dsl": {"metric": "oee", "entity": "work_order"},
                      "question": "   "
                    }
                  }
                }
                """);
        String traceId3 = blankQuestion.getJSONObject("result").getJSONObject("structuredContent").getString("traceId");
        assertEquals("dsl:metrics=oee", recorder.get(traceId3).getQuestion());
        assertEquals("dsl:metrics=oee", events.get(2).questionOrSummary());
    }

    private List<String> listToolNamesFor(String mode, DataAgentModelRouter router) throws Exception {
        DataAgentMcpProperties props = new DataAgentMcpProperties();
        props.setMode(mode);
        McpServerService svc = new McpServerService(
                pipeline, rootCauseAnalysisService, metaDataService,
                confirmProps, props, router, "0.6.1");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new McpServerController(svc, new DefaultUserContextResolver("header", ""), props)).build();
        MvcResult res = mvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JSONArray tools = JSON.parseObject(res.getResponse().getContentAsString())
                .getJSONObject("result").getJSONArray("tools");
        return tools.stream().map(o -> ((JSONObject) o).getString("name")).toList();
    }

    private JSONObject postRpc(String body) throws Exception {
        return postRpcTo(mockMvc, body);
    }

    private JSONObject postRpcTo(MockMvc mvc, String body) throws Exception {
        MvcResult result = mvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Accept", "application/json, text/event-stream")
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return JSON.parseObject(result.getResponse().getContentAsString());
    }
}

package io.opendataagent.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.config.DataAgentConfirmProperties;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.model.dto.dsl.AgentSessionContext;
import io.opendataagent.model.entity.dsl.DslDimension;
import io.opendataagent.model.entity.dsl.DslEntity;
import io.opendataagent.model.entity.dsl.DslFilter;
import io.opendataagent.model.entity.dsl.DslMetric;
import io.opendataagent.semantic.analysis.RootCauseAnalysisService;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.pipeline.SemanticQueryPipeline;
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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class McpServerControllerTest {

    @Mock private SemanticQueryPipeline pipeline;
    @Mock private RootCauseAnalysisService rootCauseAnalysisService;
    @Mock private IDslMetaDataService metaDataService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        DataAgentConfirmProperties confirmProps = new DataAgentConfirmProperties();
        confirmProps.setEnabled(true);
        confirmProps.setMode("smart");
        McpServerController controller = new McpServerController(
                pipeline,
                rootCauseAnalysisService,
                metaDataService,
                confirmProps,
                new DefaultUserContextResolver("header", ""));
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void handlesInitializePingAndToolsList() throws Exception {
        JSONObject initResp = postRpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
        assertEquals("2.0", initResp.getString("jsonrpc"));
        assertEquals(1, initResp.getIntValue("id"));
        assertEquals("2024-11-05", initResp.getJSONObject("result").getString("protocolVersion"));
        assertEquals("open-data-agent", initResp.getJSONObject("result").getJSONObject("serverInfo").getString("name"));

        JSONObject pingResp = postRpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
        assertNotNull(pingResp.getJSONObject("result"));
        assertNull(pingResp.get("error"));

        JSONObject listResp = postRpc("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
        JSONArray tools = listResp.getJSONObject("result").getJSONArray("tools");
        assertEquals(4, tools.size());
        List<String> names = tools.stream()
                .map(o -> ((JSONObject) o).getString("name"))
                .toList();
        assertEquals(List.of("query_business_data", "analyze_root_cause", "list_metrics", "list_metadata"), names);
    }

    @Test
    void queryBusinessDataRoutesThroughPipelineWithUserContextAndDomain() throws Exception {
        when(pipeline.runNonInteractive(eq("总产量是多少"), any(AgentSessionContext.class), any()))
                .thenReturn("SQL执行完成，返回 1 行数据。\n查询结果: [{\"total_output\":12000}]");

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
                                      "domain": "manufacturing"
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
        String text = result.getJSONArray("content").getJSONObject(0).getString("text");
        assertTrue(text.contains("12000"));

        ArgumentCaptor<AgentSessionContext> ctxCaptor = ArgumentCaptor.forClass(AgentSessionContext.class);
        verify(pipeline).runNonInteractive(eq("总产量是多少"), ctxCaptor.capture(), any());
        assertEquals("manufacturing", ctxCaptor.getValue().getDomainCode());
        assertEquals(Map.of("plantArea", "EAST"), ctxCaptor.getValue().getUserContext());
    }

    @Test
    void analyzeRootCauseAndCatalogToolsWorkAndFilterByDomain() throws Exception {
        RootCauseAnalysisService.RootCauseReport report = new RootCauseAnalysisService.RootCauseReport();
        report.setMetricCode("yield_rate");
        report.setMetricName("良品率");
        report.setPolarity("HIGHER_IS_BETTER");
        report.setAnalysisMode("PERIOD_COMPARISON");
        report.setDirection("LOW_ANOMALY");
        when(rootCauseAnalysisService.analyze(
                eq("yield_rate"), eq("DROP"), eq("LAST_7_DAYS"), eq("MOM"),
                isNull(), isNull(), isNull(), eq("manufacturing"), eq(Map.of())))
                .thenReturn(report);

        JSONObject rcaResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 10,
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
        assertFalse(rcaResp.getJSONObject("result").getBooleanValue("isError"));
        assertTrue(rcaResp.getJSONObject("result").getJSONArray("content")
                .getJSONObject(0).getString("text").contains("yield_rate"));

        // Catalog setup for domain filtering
        DslEntity eMfg = new DslEntity();
        eMfg.setEntityCode("work_order");
        eMfg.setEntityName("工单");
        eMfg.setDomainCode("manufacturing");
        DslEntity eSales = new DslEntity();
        eSales.setEntityCode("sales_order");
        eSales.setEntityName("销售订单");
        eSales.setDomainCode("sales");

        DslMetric m1 = new DslMetric();
        m1.setMetricCode("total_output");
        m1.setMetricName("总产量");
        m1.setEntityCode("work_order");
        DslMetric m2 = new DslMetric();
        m2.setMetricCode("gmv");
        m2.setMetricName("GMV");
        m2.setEntityCode("sales_order");

        DslDimension d1 = new DslDimension();
        d1.setDimensionCode("workshop_name");
        d1.setEntityCode("work_order");
        DslFilter f1 = new DslFilter();
        f1.setFilterCode("delayed_orders");
        f1.setEntityCode("work_order");

        when(metaDataService.getAllEntities()).thenReturn(List.of(eMfg, eSales));
        when(metaDataService.getAllMetrics()).thenReturn(List.of(m1, m2));
        when(metaDataService.getAllDimensions()).thenReturn(List.of(d1));
        when(metaDataService.getAllNamedFilters()).thenReturn(List.of(f1));

        JSONObject metricsResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 11,
                  "method": "tools/call",
                  "params": {
                    "name": "list_metrics",
                    "arguments": {"domain": "manufacturing"}
                  }
                }
                """);
        String metricsText = metricsResp.getJSONObject("result").getJSONArray("content")
                .getJSONObject(0).getString("text");
        assertTrue(metricsText.contains("total_output"));
        assertFalse(metricsText.contains("gmv"));

        JSONObject metaResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 12,
                  "method": "tools/call",
                  "params": {
                    "name": "list_metadata",
                    "arguments": {"domain": "manufacturing"}
                  }
                }
                """);
        String metaText = metaResp.getJSONObject("result").getJSONArray("content")
                .getJSONObject(0).getString("text");
        assertTrue(metaText.contains("work_order"));
        assertTrue(metaText.contains("workshop_name"));
        assertTrue(metaText.contains("delayed_orders"));
        assertFalse(metaText.contains("sales_order"));
    }

    @Test
    void rejectsRawSqlArgumentsAndInvalidJsonRpcMethods() throws Exception {
        JSONObject rawSqlResp = postRpc("""
                {
                  "jsonrpc": "2.0",
                  "id": 20,
                  "method": "tools/call",
                  "params": {
                    "name": "query_business_data",
                    "arguments": {
                      "question": "test",
                      "sql": "SELECT * FROM pg_shadow"
                    }
                  }
                }
                """);
        assertNotNull(rawSqlResp.getJSONObject("error"));
        assertEquals(-32602, rawSqlResp.getJSONObject("error").getIntValue("code"));
        verifyNoInteractions(pipeline);

        JSONObject unknownMethod = postRpc("{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"resources/delete\"}");
        assertEquals(-32601, unknownMethod.getJSONObject("error").getIntValue("code"));

        JSONObject badJson = postRpc("{not valid json");
        assertEquals(-32700, badJson.getJSONObject("error").getIntValue("code"));
    }

    private JSONObject postRpc(String body) throws Exception {
        MvcResult result = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return JSON.parseObject(result.getResponse().getContentAsString());
    }
}

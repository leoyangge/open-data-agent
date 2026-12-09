package io.opendataagent.security;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.opendataagent.agent.DataAgentFactory;
import io.opendataagent.config.ApiKeyAuthFilter;
import io.opendataagent.config.DefaultUserContextResolver;
import io.opendataagent.config.UserContextResolver;
import io.opendataagent.controller.DataAgentController;
import io.opendataagent.controller.GlobalExceptionHandler;
import io.opendataagent.controller.MemoryController;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.mapper.memory.MemorySessionArchiveMapper;
import io.opendataagent.mapper.memory.MemorySessionSummaryMapper;
import io.opendataagent.mapper.memory.MemoryUserProfileMapper;
import io.opendataagent.memory.MemoryProfileService;
import io.opendataagent.memory.SessionSnapshotStore;
import io.opendataagent.memory.impl.SpringRedisAgentStateStore;
import io.opendataagent.model.entity.memory.MemorySessionArchive;
import io.opendataagent.model.entity.memory.MemorySessionSummary;
import io.opendataagent.model.entity.memory.MemoryUserProfile;
import io.opendataagent.service.IDataAgentService;
import io.opendataagent.service.MemoryManagementService;
import io.agentscope.core.state.AgentStateStore;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SecurityAndApiTest {

    // -------------------------------------------------------------------------
    // 1. ApiKeyAuthFilter
    // -------------------------------------------------------------------------

    @Test
    void apiKeyFilterProtectsApiMcpAndAgentRpcWhileAllowingPublicAssets() throws Exception {
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter("super-secret-key-2026", true);

        // Rejects missing / wrong key on /api/v1/**, /mcp, POST / (Agent RPC),
        // and static-extension suffix / path-traversal bypass attempts on /api and /mcp
        for (String[] reqSpec : new String[][]{
                {"GET", "/api/v1/traces"},
                {"GET", "/api/v1/traces/foo.js"},
                {"GET", "/api/v1/memory/session/s1.map"},
                {"GET", "/api/v1/memory/user/u1.css"},
                {"GET", "/mcp/schema.svg"},
                {"GET", "/static/../api/v1/traces"},
                {"POST", "/api/v1/chat"},
                {"POST", "/mcp"},
                {"POST", "/"},
                {"POST", "/rpc"}
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest(reqSpec[0], reqSpec[1]);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            AtomicBoolean passed = new AtomicBoolean(false);
            FilterChain chain = (r, s) -> passed.set(true);

            filter.doFilter(req, resp, chain);
            assertFalse(passed.get(), "Should reject unauthenticated " + reqSpec[0] + " " + reqSpec[1]);
            assertEquals(401, resp.getStatus());
            JSONObject body = JSON.parseObject(resp.getContentAsString());
            assertFalse(body.getBooleanValue("ok"));
            assertEquals("UNAUTHORIZED", body.getString("code"));
        }

        // Accepts valid X-API-KEY on protected endpoints
        for (String[] reqSpec : new String[][]{
                {"POST", "/api/v1/chat"},
                {"POST", "/mcp"},
                {"POST", "/"}
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest(reqSpec[0], reqSpec[1]);
            req.addHeader("X-API-KEY", "super-secret-key-2026");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            AtomicBoolean passed = new AtomicBoolean(false);
            filter.doFilter(req, resp, (r, s) -> passed.set(true));
            assertTrue(passed.get(), "Should accept valid API key for " + reqSpec[0] + " " + reqSpec[1]);
        }

        // Rejects subtly wrong key (constant-time)
        MockHttpServletRequest wrongReq = new MockHttpServletRequest("POST", "/mcp");
        wrongReq.addHeader("X-API-KEY", "super-secret-key-2025");
        MockHttpServletResponse wrongResp = new MockHttpServletResponse();
        AtomicBoolean wrongPassed = new AtomicBoolean(false);
        filter.doFilter(wrongReq, wrongResp, (r, s) -> wrongPassed.set(true));
        assertFalse(wrongPassed.get());
        assertEquals(401, wrongResp.getStatus());

        // Allows public endpoints & OPTIONS without key
        for (String[] publicSpec : new String[][]{
                {"GET", "/"},
                {"GET", "/index.html"},
                {"GET", "/actuator/health"},
                {"GET", "/actuator/health/liveness"},
                {"GET", "/.well-known/agent-card.json"},
                {"GET", "/favicon.ico"},
                {"GET", "/static/app.js"},
                {"OPTIONS", "/api/v1/chat"},
                {"OPTIONS", "/mcp"}
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest(publicSpec[0], publicSpec[1]);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            AtomicBoolean passed = new AtomicBoolean(false);
            filter.doFilter(req, resp, (r, s) -> passed.set(true));
            assertTrue(passed.get(), "Should allow public path " + publicSpec[0] + " " + publicSpec[1]);
        }
    }

    @Test
    void apiKeyFilterFailsFastWhenRequiredButEmpty() {
        assertThrows(IllegalStateException.class, () -> new ApiKeyAuthFilter("", true));
        assertDoesNotThrow(() -> new ApiKeyAuthFilter("", false));
    }

    // -------------------------------------------------------------------------
    // 2. DefaultUserContextResolver (header / signed / jwt)
    // -------------------------------------------------------------------------

    @Test
    void userContextResolverHeaderModeParsesJsonAndShortcutHeaders() {
        DefaultUserContextResolver resolver = new DefaultUserContextResolver("header", "");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-User-Context", "{\"tenantId\":\"t-json\",\"region\":\"APAC\"}");
        req.addHeader("X-User-Tenant", "t-shortcut-ignored-because-json-wins");
        req.addHeader("X-User-Plant-Area", "EAST");
        req.addHeader("X-User-Department", "STAMPING");

        Map<String, String> ctx = resolver.resolve(req);
        assertEquals("t-json", ctx.get("tenantId"));
        assertEquals("APAC", ctx.get("region"));
        assertEquals("EAST", ctx.get("plantArea"));
        assertEquals("STAMPING", ctx.get("department"));
    }

    @Test
    void userContextResolverSignedModeVerifiesHmacAndFailsClosedOnForgedHeaders() throws Exception {
        String secret = "hmac-test-secret-32-bytes-minimum";
        DefaultUserContextResolver resolver = new DefaultUserContextResolver("signed", secret);

        String payload = "{\"tenantId\":\"t1\",\"plantArea\":\"EAST\"}";
        String validHexSig = DefaultUserContextResolver.signHmacSha256Hex(secret, payload);
        String validB64Sig = Base64.getEncoder().encodeToString(
                DefaultUserContextResolver.hmacSha256(secret, payload));

        // Valid hex signature (with optional sha256= prefix)
        MockHttpServletRequest reqHex = new MockHttpServletRequest();
        reqHex.addHeader("X-User-Context", payload);
        reqHex.addHeader("X-User-Context-Signature", "sha256=" + validHexSig);
        Map<String, String> resolvedHex = resolver.resolve(reqHex);
        assertEquals(Map.of("tenantId", "t1", "plantArea", "EAST"), resolvedHex);

        // Valid Base64 signature
        MockHttpServletRequest reqB64 = new MockHttpServletRequest();
        reqB64.addHeader("X-User-Context", payload);
        reqB64.addHeader("X-User-Context-Signature", validB64Sig);
        assertEquals(Map.of("tenantId", "t1", "plantArea", "EAST"), resolver.resolve(reqB64));

        // Forged / missing signature / unsigned shortcut header -> fail-closed (empty map)
        MockHttpServletRequest forged = new MockHttpServletRequest();
        forged.addHeader("X-User-Context", "{\"tenantId\":\"admin\"}");
        forged.addHeader("X-User-Context-Signature", validHexSig); // signature was for t1, not admin
        forged.addHeader("X-User-Tenant", "admin");
        assertTrue(resolver.resolve(forged).isEmpty());

        MockHttpServletRequest missingSig = new MockHttpServletRequest();
        missingSig.addHeader("X-User-Context", payload);
        missingSig.addHeader("X-User-Plant-Area", "EAST");
        assertTrue(resolver.resolve(missingSig).isEmpty());

        // Blank secret -> fail-closed
        DefaultUserContextResolver noSecret = new DefaultUserContextResolver("signed", "");
        assertTrue(noSecret.resolve(reqHex).isEmpty());
    }

    @Test
    void userContextResolverJwtModeVerifiesHs256AndRejectsInvalidOrExpiredTokens() throws Exception {
        String secret = "jwt-signing-secret-key-2026-secure";
        DefaultUserContextResolver resolver = new DefaultUserContextResolver("jwt", secret);

        long futureExp = Instant.now().getEpochSecond() + 3600;
        String validToken = buildHs256Jwt(secret,
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}",
                "{\"sub\":\"u-42\",\"tenantId\":\"t-jwt\",\"userContext\":{\"plantArea\":\"WEST\"},\"exp\":" + futureExp + "}");

        MockHttpServletRequest reqValid = new MockHttpServletRequest();
        reqValid.addHeader("Authorization", "Bearer " + validToken);
        reqValid.addHeader("X-User-Tenant", "spoofed-header-must-be-ignored");

        Map<String, String> ctx = resolver.resolve(reqValid);
        assertEquals("u-42", ctx.get("sub"));
        assertEquals("t-jwt", ctx.get("tenantId"));
        assertEquals("WEST", ctx.get("plantArea"));
        assertFalse(ctx.containsKey("exp"));

        // Expired token -> fail-closed
        long pastExp = Instant.now().getEpochSecond() - 60;
        String expiredToken = buildHs256Jwt(secret,
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}",
                "{\"tenantId\":\"t-jwt\",\"exp\":" + pastExp + "}");
        MockHttpServletRequest reqExpired = new MockHttpServletRequest();
        reqExpired.addHeader("Authorization", "Bearer " + expiredToken);
        assertTrue(resolver.resolve(reqExpired).isEmpty());

        // alg=none attack -> fail-closed
        String noneToken = buildHs256Jwt(secret,
                "{\"alg\":\"none\",\"typ\":\"JWT\"}",
                "{\"tenantId\":\"admin\",\"exp\":" + futureExp + "}");
        MockHttpServletRequest reqNone = new MockHttpServletRequest();
        reqNone.addHeader("Authorization", "Bearer " + noneToken);
        assertTrue(resolver.resolve(reqNone).isEmpty());

        // Wrong secret -> fail-closed
        String wrongSigToken = buildHs256Jwt("wrong-secret",
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}",
                "{\"tenantId\":\"admin\",\"exp\":" + futureExp + "}");
        MockHttpServletRequest reqWrong = new MockHttpServletRequest();
        reqWrong.addHeader("Authorization", "Bearer " + wrongSigToken);
        assertTrue(resolver.resolve(reqWrong).isEmpty());
    }

    // -------------------------------------------------------------------------
    // 3. DataAgentController POST/GET + GlobalExceptionHandler + MemoryController
    // -------------------------------------------------------------------------

    @Test
    void dataAgentControllerSupportsPostAndGetChatWithUserContextResolver() throws Exception {
        IDataAgentService svc = mock(IDataAgentService.class);
        UserContextResolver resolver = new DefaultUserContextResolver("header", "");
        when(svc.chat(eq("s-post"), eq("u-1"), eq("总产量是多少"), eq("mfg"),
                eq(Map.of("plantArea", "EAST"))))
                .thenReturn(Flux.just("ok-post"));
        when(svc.chat(eq("s-get"), isNull(), eq("良品率"), isNull(), eq(Map.of())))
                .thenReturn(Flux.just("ok-get"));

        DataAgentController controller = new DataAgentController(svc, resolver);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mvc.perform(post("/api/v1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Plant-Area", "EAST")
                        .content("{\"sessionId\":\"s-post\",\"userId\":\"u-1\",\"question\":\"总产量是多少\",\"domain\":\"mfg\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/chat")
                        .param("sessionId", "s-get")
                        .param("question", "良品率"))
                .andExpect(status().isOk());

        verify(svc).chat(eq("s-post"), eq("u-1"), eq("总产量是多少"), eq("mfg"), eq(Map.of("plantArea", "EAST")));
        verify(svc).chat(eq("s-get"), isNull(), eq("良品率"), isNull(), eq(Map.of()));
    }

    @RestController
    static class ThrowingDummyController {
        @GetMapping("/test/illegal")
        String illegal() {
            throw new IllegalArgumentException("bad parameter");
        }

        @GetMapping("/test/business")
        String business() {
            throw new DataAgentException("missing RLS context");
        }

        @GetMapping("/test/boom")
        String boom() {
            throw new RuntimeException("unexpected crash");
        }
    }

    @Test
    void globalExceptionHandlerMaps400And422And500ToStructuredJson() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ThrowingDummyController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mvc.perform(get("/test/illegal"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.message").value("bad parameter"));

        mvc.perform(get("/test/business"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.code").value("DATA_AGENT_ERROR"))
                .andExpect(jsonPath("$.message").value("missing RLS context"));

        mvc.perform(get("/test/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("unexpected crash"));
    }

    @Test
    void memoryControllerDelegatesToServiceWithExplicitMapperMethodsAndPreservesContract() {
        SessionSnapshotStore snapshotStore = mock(SessionSnapshotStore.class);
        MemorySessionArchiveMapper archiveMapper = mock(MemorySessionArchiveMapper.class);
        MemorySessionSummaryMapper summaryMapper = mock(MemorySessionSummaryMapper.class);
        MemoryUserProfileMapper profileMapper = mock(MemoryUserProfileMapper.class);
        SpringRedisAgentStateStore stateStore = mock(SpringRedisAgentStateStore.class);
        AgentStateStore agentStore = mock(AgentStateStore.class);
        MemoryProfileService profileService = mock(MemoryProfileService.class);

        MemorySessionSummary summary = new MemorySessionSummary();
        summary.setSessionId("s1");
        summary.setSummary("test summary");
        MemorySessionArchive turn = new MemorySessionArchive();
        turn.setSessionId("s1");
        turn.setQuestion("q1");
        MemoryUserProfile profile = new MemoryUserProfile();
        profile.setUserId("u1");
        profile.setProfileJson("{}");

        when(summaryMapper.selectBySessionId("s1")).thenReturn(summary);
        when(archiveMapper.selectRecentBySessionId("s1", 50)).thenReturn(List.of(turn));
        when(stateStore.getContextMessageCount("s1", DataAgentFactory.AGENT_NAME)).thenReturn(4);
        when(snapshotStore.getHistory("s1")).thenReturn(List.of());
        when(stateStore.forAgent(DataAgentFactory.AGENT_NAME)).thenReturn(agentStore);
        when(profileMapper.selectByUserId("u1")).thenReturn(profile);
        when(summaryMapper.selectRecentByUserId("u1", 20)).thenReturn(List.of(summary));
        when(profileMapper.deleteByUserId("u1")).thenReturn(1);
        when(summaryMapper.deleteByUserId("u1")).thenReturn(2);

        MemoryManagementService service = new MemoryManagementService(
                snapshotStore, archiveMapper, summaryMapper, profileMapper, stateStore, profileService);
        MemoryController controller = new MemoryController(service);

        Map<String, Object> sess = controller.sessionMemory("s1");
        assertEquals("s1", sess.get("sessionId"));
        assertEquals(summary, sess.get("summary"));
        assertEquals(List.of(turn), sess.get("recentTurns"));
        assertEquals(Map.of(DataAgentFactory.AGENT_NAME, 4), sess.get("stateMessageCount"));

        Map<String, Object> resetSess = controller.resetSessionMemory("s1");
        assertEquals(true, resetSess.get("ok"));
        assertEquals(List.of("redis_agent_state", "redis_snapshot_stack"), resetSess.get("cleared"));
        verify(agentStore).delete(null, "s1");
        verify(snapshotStore).delete("s1");

        Map<String, Object> userMem = controller.userMemory("u1");
        assertEquals("u1", userMem.get("userId"));
        assertEquals(profile, userMem.get("profile"));
        assertEquals(List.of(summary), userMem.get("summaries"));

        Map<String, Object> resetUser = controller.resetUserMemory("u1");
        assertEquals(true, resetUser.get("ok"));
        assertEquals(1, resetUser.get("deletedProfile"));
        assertEquals(2, resetUser.get("deletedSummaries"));
        verify(profileService).evictUser("u1");
    }

    private static String buildHs256Jwt(String secret, String headerJson, String payloadJson) throws Exception {
        String h = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(DefaultUserContextResolver.hmacSha256(secret, h + "." + p));
        return h + "." + p + "." + sig;
    }
}

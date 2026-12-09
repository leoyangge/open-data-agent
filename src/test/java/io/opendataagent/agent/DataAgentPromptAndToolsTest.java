package io.opendataagent.agent;

import io.agentscope.core.tool.Tool;
import io.opendataagent.agent.trace.HostTraceRecorder;
import io.opendataagent.config.DataAgentTraceProperties;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataAgentPromptAndToolsTest {

    @Test
    void standalonePromptIncludesLocalDataToolsAndExcludesExternalAgent() {
        String prompt = DataAgentPrompt.SYSTEM;
        assertTrue(prompt.contains("call_sql_agent"));
        assertTrue(prompt.contains("analyze_root_cause"));
        assertFalse(prompt.contains("call_external_agent"));
    }

    @Test
    void dataAgentToolsOnlyExposeLocalSqlAndRootCauseTools() {
        Set<String> toolNames = Arrays.stream(DataAgentTools.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Tool.class))
                .map(m -> m.getAnnotation(Tool.class).name())
                .collect(Collectors.toSet());

        assertEquals(Set.of("call_sql_agent", "analyze_root_cause"), toolNames);
    }

    @Test
    void dataAgentToolsRouteSqlQueriesLocallyWithAndWithoutChatContext() {
        SqlHitlRunner runner = mock(SqlHitlRunner.class);
        HostTraceRecorder recorder = new HostTraceRecorder(new DataAgentTraceProperties());
        DataAgentTools tools = new DataAgentTools(runner, recorder, null);

        DataAgentChatContext ctx = new DataAgentChatContext("sid-local", "u1");
        when(runner.run("总产量是多少", ctx)).thenReturn("总产量为 12000");
        assertEquals("总产量为 12000", tools.callSqlAgent("  总产量是多少  ", ctx));
        verify(runner).run("总产量是多少", ctx);

        when(runner.runNonInteractive("总产量是多少")).thenReturn("非交互总产量 12000");
        assertEquals("非交互总产量 12000", tools.callSqlAgent("总产量是多少", null));
        verify(runner).runNonInteractive("总产量是多少");
    }

    @Test
    void chatContextOnlyResolvesSqlOrChitchat() {
        DataAgentChatContext ctx = new DataAgentChatContext("sid-turn", "u1");
        assertEquals("CHITCHAT", ctx.resolveTurnType());
        ctx.recordSqlTurn("总产量是多少", null);
        assertEquals("SQL", ctx.resolveTurnType());
    }
}

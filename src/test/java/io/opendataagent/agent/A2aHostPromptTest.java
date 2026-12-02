package io.opendataagent.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class A2aHostPromptTest {

    @Test
    void standaloneModeExcludesExternalAgentTool() {
        String prompt = A2aHostPrompt.buildSystemPrompt(false, null, null);
        assertTrue(prompt.contains("call_sql_agent"));
        assertFalse(prompt.contains("call_external_agent"));
    }

    @Test
    void externalAgentModeIncludesConfiguredAgentNameAndDescription() {
        String prompt = A2aHostPrompt.buildSystemPrompt(
                true, "knowledge-agent", "Company policy and documentation Q&A");
        assertTrue(prompt.contains("call_sql_agent"));
        assertTrue(prompt.contains("call_external_agent"));
        assertTrue(prompt.contains("knowledge-agent"));
        assertTrue(prompt.contains("Company policy and documentation Q&A"));
    }
}

package io.opendataagent.controller;

import io.opendataagent.service.MemoryManagementService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Thin REST controller for tiered Redis + PostgreSQL session &amp; user memory management.
 */
@RestController
@RequestMapping("/api/v1/memory")
public class MemoryController {

    private final MemoryManagementService memoryManagementService;

    public MemoryController(MemoryManagementService memoryManagementService) {
        this.memoryManagementService = memoryManagementService;
    }

    @GetMapping(value = "/session/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> sessionMemory(@PathVariable String sessionId) {
        return memoryManagementService.getSessionMemory(sessionId);
    }

    /**
     * Clear short-term Redis conversation state and semantic snapshot stack for a session.
     */
    @DeleteMapping(value = "/session/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> resetSessionMemory(@PathVariable String sessionId) {
        return memoryManagementService.resetSessionMemory(sessionId);
    }

    @GetMapping(value = "/user/{userId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> userMemory(@PathVariable String userId) {
        return memoryManagementService.getUserMemory(userId);
    }

    /**
     * Clear long-term profile and session summaries for a user (forget / reset).
     */
    @DeleteMapping(value = "/user/{userId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> resetUserMemory(@PathVariable String userId) {
        return memoryManagementService.resetUserMemory(userId);
    }
}

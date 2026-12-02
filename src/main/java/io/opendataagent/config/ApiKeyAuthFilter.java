package io.opendataagent.config;

import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * API-Key gateway filter for {@code /api/v1/**}.
 * <p>
 * When {@code data-agent.security.api-key} is configured, every request to {@code /api/v1/**}
 * must provide a matching {@code X-API-KEY} header.
 * For smooth local Quickstart, {@code api-key-required} defaults to {@code false} (logs a warning
 * when no key is set); set {@code data-agent.security.api-key-required=true} in production to fail-fast.
 */
@Slf4j
@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private final String apiKey;

    public ApiKeyAuthFilter(
            @Value("${data-agent.security.api-key:}") String apiKey,
            @Value("${data-agent.security.api-key-required:false}") boolean apiKeyRequired) {
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) {
            if (apiKeyRequired) {
                throw new IllegalStateException(
                        "data-agent.security.api-key must be configured when api-key-required=true");
            }
            log.warn("[Security] data-agent.security.api-key is empty; /api/v1/** is running in open local quickstart mode.");
        }
        this.apiKey = key;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        if (apiKey.isEmpty()) {
            return true;
        }
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String got = request.getHeader("X-API-KEY");
        if (apiKey.equals(got == null ? "" : got.trim())) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("[Security] Rejected {}{} due to invalid X-API-KEY", request.getMethod(), request.getRequestURI());
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        JSONObject body = new JSONObject();
        body.put("ok", false);
        body.put("message", "unauthorized: missing or invalid X-API-KEY");
        response.getWriter().write(body.toJSONString());
    }
}

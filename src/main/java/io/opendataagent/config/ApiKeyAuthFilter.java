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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;

/**
 * API-Key gateway filter for {@code /api/v1/**}, {@code /mcp/**}, and Agent RPC endpoints.
 * <p>
 * When {@code data-agent.security.api-key} is configured, every protected request must provide
 * a matching {@code X-API-KEY} header verified using constant-time {@link MessageDigest#isEqual}.
 * Public UI assets ({@code GET /}, {@code GET /index.html}, static resources), health checks
 * ({@code /actuator/health}), {@code /.well-known/agent-card.json}, and CORS {@code OPTIONS}
 * preflight requests are allowed without an API key.
 */
@Slf4j
@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final List<String> STATIC_EXTENSIONS = List.of(
            ".css", ".js", ".png", ".jpg", ".jpeg", ".gif", ".svg",
            ".ico", ".woff", ".woff2", ".ttf", ".eot", ".map");

    private final String apiKey;
    private final byte[] apiKeyDigest;

    public ApiKeyAuthFilter(
            @Value("${data-agent.security.api-key:}") String apiKey,
            @Value("${data-agent.security.api-key-required:false}") boolean apiKeyRequired) {
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) {
            if (apiKeyRequired) {
                throw new IllegalStateException(
                        "data-agent.security.api-key must be configured when api-key-required=true");
            }
            log.warn("[Security] data-agent.security.api-key is empty; running in open local quickstart mode.");
        }
        this.apiKey = key;
        this.apiKeyDigest = key.isEmpty() ? new byte[0] : sha256(key);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (request == null) {
            return true;
        }
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        if (apiKey.isEmpty()) {
            return true;
        }
        String path = normalizePath(request);
        boolean readMethod = "GET".equalsIgnoreCase(request.getMethod())
                || "HEAD".equalsIgnoreCase(request.getMethod());

        if (readMethod && isPublicPath(path)) {
            return true;
        }
        return false;
    }

    private static boolean isPublicPath(String path) {
        if (path == null
                || path.contains("..")
                || "/api".equals(path)
                || path.startsWith("/api/")
                || "/mcp".equals(path)
                || path.startsWith("/mcp/")) {
            return false;
        }
        if ("/".equals(path)
                || "/index.html".equals(path)
                || "/favicon.ico".equals(path)
                || "/actuator/health".equals(path)
                || path.startsWith("/actuator/health/")
                || "/.well-known/agent-card.json".equals(path)
                || path.startsWith("/static/")
                || path.startsWith("/assets/")) {
            return true;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        for (String ext : STATIC_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            String stripped = uri.substring(ctx.length());
            return stripped.isEmpty() ? "/" : stripped;
        }
        return uri;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String got = request.getHeader("X-API-KEY");
        if (matchesApiKey(got)) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("[Security] Rejected {} {} due to invalid X-API-KEY", request.getMethod(), request.getRequestURI());
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        JSONObject body = new JSONObject();
        body.put("ok", false);
        body.put("code", "UNAUTHORIZED");
        body.put("message", "unauthorized: missing or invalid X-API-KEY");
        response.getWriter().write(body.toJSONString());
    }

    private boolean matchesApiKey(String provided) {
        if (provided == null) {
            return false;
        }
        String trimmed = provided.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(apiKeyDigest, sha256(trimmed));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}

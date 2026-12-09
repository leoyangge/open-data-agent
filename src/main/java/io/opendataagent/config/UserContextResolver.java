package io.opendataagent.config;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Map;

/**
 * Pluggable user identity / RLS context resolver.
 * <p>
 * Implementations extract key-value attributes (such as {@code tenantId}, {@code plantArea},
 * {@code department}) from an incoming HTTP request to bind {@code :user.<key>} parameters
 * during semantic RLS enrichment.
 */
public interface UserContextResolver {

    /**
     * Resolves verified user context attributes for the current HTTP request.
     * Must fail-closed (return an empty map) when verification fails.
     *
     * @param request incoming servlet request (may be {@code null})
     * @return immutable or isolated map of resolved user context key-value pairs (never {@code null})
     */
    Map<String, String> resolve(HttpServletRequest request);
}

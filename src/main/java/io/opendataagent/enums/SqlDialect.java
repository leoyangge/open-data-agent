package io.opendataagent.enums;

import java.util.List;
import java.util.Locale;

/**
 * Supported business database SQL dialect (PostgreSQL-only).
 * Encapsulates display name, read-only session init SQL, and forbidden functions.
 */
public enum SqlDialect {
    POSTGRESQL("postgresql", "PostgreSQL");

    private final String value;
    private final String displayName;

    SqlDialect(String value, String displayName) {
        this.value = value;
        this.displayName = displayName;
    }

    public String getValue() {
        return value;
    }

    public String getDisplayName() {
        return displayName;
    }

    /**
     * Builds PostgreSQL Hikari connectionInitSql enforcing read-only mode and statement timeout.
     */
    public String buildConnectionInitSql(boolean readOnly, int timeoutMs) {
        int safeTimeout = Math.max(1000, timeoutMs);
        return readOnly
                ? "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY; SET statement_timeout = " + safeTimeout
                : "SET statement_timeout = " + safeTimeout;
    }

    /**
     * PostgreSQL dangerous functions/keywords blocked in read-only SQL execution.
     */
    public List<String> extraForbiddenKeywords() {
        return List.of("pg_sleep", "pg_terminate_backend", "copy", "lo_import", "lo_export");
    }

    /**
     * Validate JDBC URL dialect. Rejects non-PostgreSQL URLs loudly.
     */
    public static SqlDialect detectFromJdbcUrl(String jdbcUrl, SqlDialect fallback) {
        if (jdbcUrl != null) {
            String lower = jdbcUrl.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("jdbc:postgresql:")) {
                return POSTGRESQL;
            }
            if (lower.startsWith("jdbc:") && !lower.startsWith("jdbc:postgresql:")) {
                throw new IllegalArgumentException("Only PostgreSQL JDBC URLs are supported, got: " + jdbcUrl);
            }
        }
        return fallback != null ? fallback : POSTGRESQL;
    }

    /**
     * Resolve configured SQL dialect. Fail fast on unsupported values.
     */
    public static SqlDialect fromValue(String value) {
        if (value == null || value.isBlank()) {
            return POSTGRESQL;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if ("postgresql".equals(normalized) || "postgres".equals(normalized) || "pg".equals(normalized)) {
            return POSTGRESQL;
        }
        throw new IllegalArgumentException("Unsupported SQL dialect: " + value
                + " (only postgresql is supported)");
    }
}

package io.opendataagent.enums;

import java.util.List;
import java.util.Locale;

/**
 * Supported business database SQL dialects.
 * Encapsulates dialect-specific display names, read-only session init SQL, and forbidden functions.
 */
public enum SqlDialect {
    POSTGRESQL("postgresql", "PostgreSQL"),
    MYSQL("mysql", "MySQL");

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
     * Builds dialect-specific Hikari connectionInitSql enforcing read-only mode and statement timeout.
     */
    public String buildConnectionInitSql(boolean readOnly, int timeoutMs) {
        int safeTimeout = Math.max(1000, timeoutMs);
        return switch (this) {
            case POSTGRESQL -> readOnly
                    ? "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY; SET statement_timeout = " + safeTimeout
                    : "SET statement_timeout = " + safeTimeout;
            case MYSQL -> readOnly
                    ? "SET SESSION TRANSACTION READ ONLY; SET SESSION max_execution_time = " + safeTimeout
                    : "SET SESSION max_execution_time = " + safeTimeout;
        };
    }

    /**
     * Dialect-specific dangerous functions/keywords blocked in read-only SQL execution.
     */
    public List<String> extraForbiddenKeywords() {
        return switch (this) {
            case POSTGRESQL -> List.of("pg_sleep", "pg_terminate_backend", "copy", "lo_import", "lo_export");
            case MYSQL -> List.of("sleep", "benchmark", "load_file", "outfile", "dumpfile");
        };
    }

    /**
     * Detect dialect from JDBC URL prefix, falling back to configured dialect when unrecognized.
     */
    public static SqlDialect detectFromJdbcUrl(String jdbcUrl, SqlDialect fallback) {
        if (jdbcUrl != null) {
            String lower = jdbcUrl.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:mariadb:")) {
                return MYSQL;
            }
            if (lower.startsWith("jdbc:postgresql:")) {
                return POSTGRESQL;
            }
        }
        return fallback != null ? fallback : POSTGRESQL;
    }

    /**
     * Resolve configured SQL dialect. Fail fast on unsupported values.
     */
    public static SqlDialect fromValue(String value) {
        if (value != null) {
            for (SqlDialect dialect : values()) {
                if (dialect.value.equalsIgnoreCase(value.trim())) {
                    return dialect;
                }
            }
        }
        throw new IllegalArgumentException("Unsupported SQL dialect: " + value
                + " (supported: postgresql, mysql)");
    }
}

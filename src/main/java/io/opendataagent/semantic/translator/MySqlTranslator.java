package io.opendataagent.semantic.translator;

import io.opendataagent.enums.SqlDialect;

import java.util.Locale;

/**
 * Deterministic SQL translator for MySQL 8+ business databases.
 */
public class MySqlTranslator extends AbstractDslTranslator {

    @Override
    public SqlDialect getDialect() {
        return SqlDialect.MYSQL;
    }

    @Override
    protected String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return identifier;
        }
        if (identifier.contains("(") || identifier.contains(" ")
                || identifier.contains("?") || identifier.contains("=")) {
            return identifier;
        }

        String[] parts = identifier.split("\\.", -1);
        StringBuilder quoted = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String part = stripQuotes(parts[i]);
            if (!part.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
                throw new IllegalArgumentException("Invalid identifier: " + identifier);
            }
            if (i > 0) {
                quoted.append('.');
            }
            quoted.append('`').append(part.replace("`", "``")).append('`');
        }
        return quoted.toString();
    }

    @Override
    protected String formatTimeBucket(String quotedColumn, String granularity) {
        if (granularity == null || granularity.isBlank()) {
            throw new IllegalArgumentException("Time granularity must not be blank");
        }
        return switch (granularity.trim().toUpperCase(Locale.ROOT)) {
            case "DAY" -> "DATE_FORMAT(" + quotedColumn + ", '%Y-%m-%d')";
            case "WEEK" -> "DATE_FORMAT(DATE_SUB(" + quotedColumn
                    + ", INTERVAL WEEKDAY(" + quotedColumn + ") DAY), '%Y-%m-%d')";
            case "MONTH" -> "DATE_FORMAT(" + quotedColumn + ", '%Y-%m-01')";
            case "QUARTER" -> "CONCAT(YEAR(" + quotedColumn
                    + "), '-', LPAD((QUARTER(" + quotedColumn + ") - 1) * 3 + 1, 2, '0'), '-01')";
            case "YEAR" -> "DATE_FORMAT(" + quotedColumn + ", '%Y-01-01')";
            default -> throw new IllegalArgumentException("Unsupported time granularity: " + granularity);
        };
    }

    private String stripQuotes(String raw) {
        if (raw != null && raw.length() >= 2) {
            if ((raw.startsWith("`") && raw.endsWith("`"))
                    || (raw.startsWith("\"") && raw.endsWith("\""))) {
                return raw.substring(1, raw.length() - 1);
            }
        }
        return raw;
    }
}

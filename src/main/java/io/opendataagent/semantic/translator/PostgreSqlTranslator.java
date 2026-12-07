package io.opendataagent.semantic.translator;

import io.opendataagent.enums.SqlDialect;

import java.util.Locale;

public class PostgreSqlTranslator extends AbstractDslTranslator {

    @Override
    public SqlDialect getDialect() {
        return SqlDialect.POSTGRESQL;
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
            quoted.append('"').append(part.replace("\"", "\"\"")).append('"');
        }
        return quoted.toString();
    }

    @Override
    protected String formatTimeBucket(String quotedColumn, String granularity) {
        if (granularity == null || granularity.isBlank()) {
            throw new IllegalArgumentException("Time granularity must not be blank");
        }
        String unit = switch (granularity.trim().toUpperCase(Locale.ROOT)) {
            case "DAY" -> "day";
            case "WEEK" -> "week";
            case "MONTH" -> "month";
            case "QUARTER" -> "quarter";
            case "YEAR" -> "year";
            default -> throw new IllegalArgumentException("Unsupported time granularity: " + granularity);
        };
        return "CAST(DATE_TRUNC('" + unit + "', " + quotedColumn + ") AS DATE)";
    }

    @Override
    protected String formatBucketShift(String quotedBucketExpr, String comparisonType, String granularity) {
        String cmp = comparisonType == null ? "MOM" : comparisonType.trim().toUpperCase(Locale.ROOT);
        String g = granularity == null ? "MONTH" : granularity.trim().toUpperCase(Locale.ROOT);
        String interval;
        if ("YOY".equals(cmp)) {
            interval = "WEEK".equals(g) ? "52 weeks" : "1 year";
        } else {
            interval = switch (g) {
                case "DAY" -> "1 day";
                case "WEEK" -> "1 week";
                case "MONTH" -> "1 month";
                case "QUARTER" -> "3 months";
                case "YEAR" -> "1 year";
                default -> "1 month";
            };
        }
        return "CAST(" + quotedBucketExpr + " - INTERVAL '" + interval + "' AS DATE)";
    }

    private String stripQuotes(String raw) {
        if (raw != null && raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
            return raw.substring(1, raw.length() - 1);
        }
        return raw;
    }
}

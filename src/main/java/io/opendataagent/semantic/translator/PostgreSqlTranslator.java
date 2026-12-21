package io.opendataagent.semantic.translator;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL.TimeBucket;

import java.util.List;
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
        String unit = normalizeTruncUnit(granularity);
        if ("hour".equals(unit)) {
            return "DATE_TRUNC('hour', " + quotedColumn + ")";
        }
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
            interval = formatStepInterval(g);
        }
        if ("HOUR".equals(g)) {
            return quotedBucketExpr + " - INTERVAL '" + interval + "'";
        }
        return "CAST(" + quotedBucketExpr + " - INTERVAL '" + interval + "' AS DATE)";
    }

    @Override
    protected String buildCalendarSpineSql(TimeBucket tb, String rawCteName, List<Object> parameters) {
        String qBucket = quoteIdentifier(tb.getAlias());
        String unit = normalizeTruncUnit(tb.getGranularity());
        String step = formatStepInterval(tb.getGranularity());
        boolean hourly = "hour".equals(unit);
        if (tb.getRangeStart() != null && tb.getRangeEnd() != null) {
            parameters.add(tb.getRangeStart());
            parameters.add(tb.getRangeEnd());
            if (hourly) {
                return "SELECT gs AS " + qBucket
                        + " FROM GENERATE_SERIES("
                        + "DATE_TRUNC('hour', CAST(? AS TIMESTAMP)), "
                        + "DATE_TRUNC('hour', CAST(? AS TIMESTAMP) - INTERVAL '1 hour'), "
                        + "INTERVAL '1 hour') AS gs";
            }
            return "SELECT CAST(gs AS DATE) AS " + qBucket
                    + " FROM GENERATE_SERIES("
                    + "CAST(DATE_TRUNC('" + unit + "', CAST(? AS DATE)) AS DATE), "
                    + "CAST(DATE_TRUNC('" + unit + "', CAST(? AS DATE) - INTERVAL '1 day') AS DATE), "
                    + "INTERVAL '" + step + "') AS gs";
        }
        if (hourly) {
            return "SELECT gs AS " + qBucket
                    + " FROM GENERATE_SERIES("
                    + "(SELECT MIN(" + rawCteName + "." + qBucket + ") FROM " + rawCteName + "), "
                    + "(SELECT MAX(" + rawCteName + "." + qBucket + ") FROM " + rawCteName + "), "
                    + "INTERVAL '1 hour') AS gs";
        }
        return "SELECT CAST(gs AS DATE) AS " + qBucket
                + " FROM GENERATE_SERIES("
                + "(SELECT MIN(" + rawCteName + "." + qBucket + ") FROM " + rawCteName + "), "
                + "(SELECT MAX(" + rawCteName + "." + qBucket + ") FROM " + rawCteName + "), "
                + "INTERVAL '" + step + "') AS gs";
    }

    private String normalizeTruncUnit(String granularity) {
        if (granularity == null || granularity.isBlank()) {
            throw new IllegalArgumentException("Time granularity must not be blank");
        }
        return switch (granularity.trim().toUpperCase(Locale.ROOT)) {
            case "HOUR" -> "hour";
            case "DAY" -> "day";
            case "WEEK" -> "week";
            case "MONTH" -> "month";
            case "QUARTER" -> "quarter";
            case "YEAR" -> "year";
            default -> throw new IllegalArgumentException("Unsupported time granularity: " + granularity);
        };
    }

    private String formatStepInterval(String granularity) {
        if (granularity == null || granularity.isBlank()) {
            return "1 month";
        }
        return switch (granularity.trim().toUpperCase(Locale.ROOT)) {
            case "HOUR" -> "1 hour";
            case "DAY" -> "1 day";
            case "WEEK" -> "1 week";
            case "MONTH" -> "1 month";
            case "QUARTER" -> "3 months";
            case "YEAR" -> "1 year";
            default -> throw new IllegalArgumentException("Unsupported time granularity: " + granularity);
        };
    }

    private String stripQuotes(String raw) {
        if (raw != null && raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
            return raw.substring(1, raw.length() - 1);
        }
        return raw;
    }
}

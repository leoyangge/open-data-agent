package io.opendataagent.model.dto.dsl;

import lombok.Data;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic relative or explicit date/timestamp range filter for PostgreSQL queries.
 * Compiles to index-friendly half-open predicates {@code col >= ? AND col < ?}.
 */
@Data
public class SemanticTimeRange {

    public static final Set<String> SUPPORTED_PRESETS = Set.of(
            "LAST_24_HOURS", "LAST_48_HOURS",
            "TODAY", "YESTERDAY",
            "LAST_7_DAYS", "LAST_30_DAYS",
            "THIS_WEEK", "LAST_WEEK",
            "THIS_MONTH", "LAST_MONTH",
            "THIS_QUARTER", "LAST_QUARTER",
            "THIS_YEAR", "LAST_YEAR", "YTD",
            "CUSTOM"
    );

    private static volatile ZoneId defaultZoneId = ZoneId.of("Asia/Shanghai");

    public static ZoneId getDefaultZoneId() {
        return defaultZoneId;
    }

    public static void setDefaultZoneId(ZoneId zoneId) {
        if (zoneId != null) {
            defaultZoneId = zoneId;
        }
    }

    /** Optional date/timestamp attribute or dimension code; falls back to main entity's default_time_column */
    private String field;

    /** Relative preset (e.g. LAST_7_DAYS, THIS_MONTH, LAST_MONTH, YESTERDAY, CUSTOM) */
    private String preset;

    /** Inclusive start date (YYYY-MM-DD) for CUSTOM preset */
    private String startDate;

    /** Inclusive end date (YYYY-MM-DD) for CUSTOM preset */
    private String endDate;

    /** Optional anchor date (YYYY-MM-DD) overriding LocalDate.now() for deterministic evaluation */
    private String anchorDate;

    public record TimestampBounds(Timestamp startInclusive, Timestamp endExclusive) {
    }

    public boolean isHourlyPreset() {
        String p = normalizedPreset();
        return "LAST_24_HOURS".equals(p) || "LAST_48_HOURS".equals(p);
    }

    public TimestampBounds resolveTimestampBounds() {
        return resolveTimestampBounds(defaultZoneId);
    }

    public TimestampBounds resolveTimestampBounds(ZoneId zoneId) {
        ZoneId zone = zoneId != null ? zoneId : defaultZoneId;
        String p = normalizedPreset();
        int hours = "LAST_48_HOURS".equals(p) ? 48 : 24;
        ZonedDateTime end;
        if (anchorDate != null && !anchorDate.isBlank()) {
            end = LocalDate.parse(anchorDate.trim()).plusDays(1).atStartOfDay(zone);
        } else {
            end = ZonedDateTime.now(zone).truncatedTo(ChronoUnit.MINUTES);
        }
        ZonedDateTime start = end.minusHours(hours);
        return new TimestampBounds(Timestamp.from(start.toInstant()), Timestamp.from(end.toInstant()));
    }

    public record DateBounds(LocalDate startInclusive, LocalDate endExclusive) {

        /**
         * Shifts this date window backward by one equivalent period for MoM / PoP or YoY comparison.
         */
        public DateBounds shiftPrevious(String preset, String comparisonType) {
            String cmp = comparisonType == null ? "MOM" : comparisonType.trim().toUpperCase(Locale.ROOT);
            if ("YOY".equals(cmp)) {
                return new DateBounds(startInclusive.minusYears(1), endExclusive.minusYears(1));
            }
            String p = preset == null ? "CUSTOM" : preset.trim().toUpperCase(Locale.ROOT);
            return switch (p) {
                case "THIS_MONTH", "LAST_MONTH" ->
                        new DateBounds(startInclusive.minusMonths(1), endExclusive.minusMonths(1));
                case "THIS_QUARTER", "LAST_QUARTER" ->
                        new DateBounds(startInclusive.minusMonths(3), endExclusive.minusMonths(3));
                case "THIS_YEAR", "LAST_YEAR", "YTD" ->
                        new DateBounds(startInclusive.minusYears(1), endExclusive.minusYears(1));
                case "THIS_WEEK", "LAST_WEEK" ->
                        new DateBounds(startInclusive.minusWeeks(1), endExclusive.minusWeeks(1));
                default -> {
                    long days = java.time.temporal.ChronoUnit.DAYS.between(startInclusive, endExclusive);
                    yield new DateBounds(startInclusive.minusDays(days), startInclusive);
                }
            };
        }

        /**
         * Expands the start boundary backward by one comparison period so bucketed YoY/MoM self-joins
         * retain previous-period data for the earliest displayed time bucket.
         */
        public LocalDate expandStartForComparison(String comparisonType, String granularity) {
            String cmp = comparisonType == null ? "MOM" : comparisonType.trim().toUpperCase(Locale.ROOT);
            String g = granularity == null ? "MONTH" : granularity.trim().toUpperCase(Locale.ROOT);
            LocalDate alignedStart = truncateToGranularity(startInclusive, g);
            if ("YOY".equals(cmp)) {
                return "WEEK".equals(g) ? alignedStart.minusWeeks(52) : alignedStart.minusYears(1);
            }
            return switch (g) {
                case "HOUR", "DAY" -> alignedStart.minusDays(1);
                case "WEEK" -> alignedStart.minusWeeks(1);
                case "MONTH" -> alignedStart.minusMonths(1);
                case "QUARTER" -> alignedStart.minusMonths(3);
                case "YEAR" -> alignedStart.minusYears(1);
                default -> alignedStart.minusMonths(1);
            };
        }

        /**
         * Truncates a date to the start of its calendar bucket (aligned with PostgreSQL DATE_TRUNC).
         */
        public static LocalDate truncateToGranularity(LocalDate date, String granularity) {
            if (date == null) {
                return null;
            }
            String g = granularity == null ? "DAY" : granularity.trim().toUpperCase(Locale.ROOT);
            return switch (g) {
                case "WEEK" -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                case "MONTH" -> date.withDayOfMonth(1);
                case "QUARTER" -> {
                    int qMonth = ((date.getMonthValue() - 1) / 3) * 3 + 1;
                    yield LocalDate.of(date.getYear(), qMonth, 1);
                }
                case "YEAR" -> LocalDate.of(date.getYear(), 1, 1);
                default -> date;
            };
        }
    }

    public String normalizedPreset() {
        if (preset == null || preset.isBlank()) {
            return (startDate != null && !startDate.isBlank()) ? "CUSTOM" : null;
        }
        return preset.trim().toUpperCase(Locale.ROOT);
    }

    public DateBounds resolveBounds() {
        return resolveBounds(defaultZoneId);
    }

    public DateBounds resolveBounds(ZoneId zoneId) {
        LocalDate anchor = (anchorDate != null && !anchorDate.isBlank())
                ? LocalDate.parse(anchorDate.trim())
                : LocalDate.now(zoneId != null ? zoneId : defaultZoneId);
        return resolveBounds(anchor);
    }

    public DateBounds resolveBounds(LocalDate anchor) {
        String p = normalizedPreset();
        if (p == null) {
            throw new IllegalArgumentException("timeRange.preset 不能为空");
        }
        return switch (p) {
            case "LAST_24_HOURS" -> new DateBounds(anchor.minusDays(1), anchor.plusDays(1));
            case "LAST_48_HOURS" -> new DateBounds(anchor.minusDays(2), anchor.plusDays(1));
            case "TODAY" -> new DateBounds(anchor, anchor.plusDays(1));
            case "YESTERDAY" -> new DateBounds(anchor.minusDays(1), anchor);
            case "LAST_7_DAYS" -> new DateBounds(anchor.minusDays(6), anchor.plusDays(1));
            case "LAST_30_DAYS" -> new DateBounds(anchor.minusDays(29), anchor.plusDays(1));
            case "THIS_WEEK" -> {
                LocalDate monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                yield new DateBounds(monday, monday.plusWeeks(1));
            }
            case "LAST_WEEK" -> {
                LocalDate thisMonday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                yield new DateBounds(thisMonday.minusWeeks(1), thisMonday);
            }
            case "THIS_MONTH" -> {
                LocalDate first = anchor.withDayOfMonth(1);
                yield new DateBounds(first, first.plusMonths(1));
            }
            case "LAST_MONTH" -> {
                LocalDate firstThis = anchor.withDayOfMonth(1);
                yield new DateBounds(firstThis.minusMonths(1), firstThis);
            }
            case "THIS_QUARTER" -> {
                int qMonth = ((anchor.getMonthValue() - 1) / 3) * 3 + 1;
                LocalDate first = LocalDate.of(anchor.getYear(), qMonth, 1);
                yield new DateBounds(first, first.plusMonths(3));
            }
            case "LAST_QUARTER" -> {
                int qMonth = ((anchor.getMonthValue() - 1) / 3) * 3 + 1;
                LocalDate firstThis = LocalDate.of(anchor.getYear(), qMonth, 1);
                yield new DateBounds(firstThis.minusMonths(3), firstThis);
            }
            case "THIS_YEAR" -> {
                LocalDate first = LocalDate.of(anchor.getYear(), 1, 1);
                yield new DateBounds(first, first.plusYears(1));
            }
            case "YTD" -> new DateBounds(LocalDate.of(anchor.getYear(), 1, 1), anchor.plusDays(1));
            case "LAST_YEAR" -> {
                LocalDate firstThis = LocalDate.of(anchor.getYear(), 1, 1);
                yield new DateBounds(firstThis.minusYears(1), firstThis);
            }
            case "CUSTOM" -> {
                if (startDate == null || startDate.isBlank() || endDate == null || endDate.isBlank()) {
                    throw new IllegalArgumentException("CUSTOM timeRange 必须提供 startDate 与 endDate");
                }
                LocalDate s = LocalDate.parse(startDate.trim());
                LocalDate e = LocalDate.parse(endDate.trim());
                if (e.isBefore(s)) {
                    throw new IllegalArgumentException("timeRange.endDate 不能早于 startDate");
                }
                yield new DateBounds(s, e.plusDays(1));
            }
            default -> throw new IllegalArgumentException("不支持的 timeRange.preset: " + preset);
        };
    }
}

package io.opendataagent.semantic.enricher;

import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Locale;

/**
 * SQL 参数强类型转换工具：依据元数据 {@code data_type} 将字符串字面值转为 JDBC 绑定类型，
 * 解析失败时记录告警并安全回退原字符串，由下游 {@code EXPLAIN} 检出。
 */
@Slf4j
public final class SqlParameterCoercer {

    private SqlParameterCoercer() {
    }

    /**
     * 按列数据类型将字符串值转换为强类型 JDBC 参数。
     *
     * @param rawValue 原始字符串值
     * @param dataType 元数据列类型（如 int4 / decimal / bool / date / timestamp / varchar）
     * @return 强类型参数对象，或原字符串
     */
    public static Object coerce(String rawValue, String dataType) {
        if (rawValue == null) {
            return null;
        }
        if (dataType == null || dataType.isBlank()) {
            return rawValue;
        }
        String trimmed = rawValue.trim();
        String normalizedType = normalizeDataType(dataType);
        try {
            return switch (normalizedType) {
                case "int", "int2", "int4", "integer", "smallint" -> Integer.valueOf(trimmed);
                case "bigint", "int8", "long" -> Long.valueOf(trimmed);
                case "decimal", "numeric", "float", "float4", "float8",
                     "double", "real", "double precision" -> new BigDecimal(trimmed);
                case "bool", "boolean" -> parseBoolean(trimmed, rawValue);
                case "date" -> Date.valueOf(LocalDate.parse(trimmed));
                case "timestamp", "timestamptz", "datetime" -> parseTimestamp(trimmed);
                default -> rawValue;
            };
        } catch (Exception e) {
            log.warn("[SqlParameterCoercer] 参数类型转换失败，回退原值: raw={}, dataType={}, error={}",
                    rawValue, dataType, e.getMessage());
            return rawValue;
        }
    }

    private static String normalizeDataType(String dataType) {
        String lower = dataType.trim().toLowerCase(Locale.ROOT);
        int paren = lower.indexOf('(');
        if (paren > 0) {
            lower = lower.substring(0, paren).trim();
        }
        return lower;
    }

    private static Object parseBoolean(String trimmed, String rawValue) {
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if ("true".equals(lower) || "1".equals(lower) || "t".equals(lower) || "yes".equals(lower)) {
            return Boolean.TRUE;
        }
        if ("false".equals(lower) || "0".equals(lower) || "f".equals(lower) || "no".equals(lower)) {
            return Boolean.FALSE;
        }
        log.warn("[SqlParameterCoercer] 布尔参数无法识别，回退原值: raw={}", rawValue);
        return rawValue;
    }

    private static Timestamp parseTimestamp(String trimmed) {
        String iso = trimmed.indexOf(' ') > 0 && trimmed.indexOf('T') < 0
                ? trimmed.replace(' ', 'T')
                : trimmed;
        if (iso.endsWith("Z") || iso.matches(".*[+-]\\d{2}:?\\d{2}$")) {
            Instant instant = OffsetDateTime.parse(iso).toInstant();
            return Timestamp.from(instant);
        }
        return Timestamp.valueOf(LocalDateTime.parse(iso));
    }
}

package io.opendataagent.semantic.enricher;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class SqlParameterCoercerTest {

    @Test
    void coercesNumericBooleanAndTemporalTypes() {
        assertEquals(10, SqlParameterCoercer.coerce("10", "int4"));
        assertEquals(9999999999L, SqlParameterCoercer.coerce("9999999999", "bigint"));
        assertEquals(new BigDecimal("85.5"), SqlParameterCoercer.coerce("85.5", "numeric(10,2)"));
        assertEquals(Boolean.TRUE, SqlParameterCoercer.coerce("true", "boolean"));
        assertEquals(Boolean.FALSE, SqlParameterCoercer.coerce("0", "bool"));
        assertEquals(Date.valueOf("2026-05-01"), SqlParameterCoercer.coerce("2026-05-01", "date"));
        assertInstanceOf(Timestamp.class,
                SqlParameterCoercer.coerce("2026-05-01 12:30:00", "timestamp"));
        assertInstanceOf(Timestamp.class,
                SqlParameterCoercer.coerce("2026-05-01T12:30:00Z", "timestamptz"));
    }

    @Test
    void fallsBackGracefullyOnNullBlankOrInvalidValues() {
        assertNull(SqlParameterCoercer.coerce(null, "int4"));
        assertEquals("abc", SqlParameterCoercer.coerce("abc", null));
        assertEquals("abc", SqlParameterCoercer.coerce("abc", "varchar(64)"));
        assertEquals("not-a-num", SqlParameterCoercer.coerce("not-a-num", "int4"));
        assertEquals("not-a-date", SqlParameterCoercer.coerce("not-a-date", "date"));
    }
}

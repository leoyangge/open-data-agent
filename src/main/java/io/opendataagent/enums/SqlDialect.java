package io.opendataagent.enums;

public enum SqlDialect {
    POSTGRESQL("postgresql");

    private final String value;

    SqlDialect(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    /**
     * Resolve configured SQL dialect. Fail fast on unsupported values.
     */
    public static SqlDialect fromValue(String value) {
        for (SqlDialect dialect : values()) {
            if (dialect.value.equalsIgnoreCase(value)) {
                return dialect;
            }
        }
        throw new IllegalArgumentException("Unsupported SQL dialect: " + value
                + " (currently supported: " + POSTGRESQL.value + ")");
    }
}

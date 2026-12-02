package io.opendataagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Isolated read-only business datasource properties.
 * When url is blank, it falls back to the primary datasource URL while still using
 * an isolated read-only Hikari pool with statement_timeout and maxRows guardrails.
 */
@Data
@Component
@ConfigurationProperties(prefix = "data-agent.business-datasource")
public class BusinessDataSourceProperties {

    /** Optional independent JDBC URL for the business database */
    private String url;

    /** Read-only database username */
    private String username;

    /** Read-only database password */
    private String password;

    /** JDBC driver class name (optional) */
    private String driverClassName;

    /** Force read-only connections on the Hikari pool */
    private boolean readOnly = true;

    /** Isolated connection pool size */
    private int maximumPoolSize = 10;

    /** PostgreSQL statement timeout in milliseconds */
    private int statementTimeoutMs = 10_000;

    /** Maximum rows returned per query to protect JVM memory */
    private int maxRows = 500;
}

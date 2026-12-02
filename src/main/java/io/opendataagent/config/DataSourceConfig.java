package io.opendataagent.config;

import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;

/**
 * Dual-datasource configuration:
 * <ul>
 *   <li>{@code metaDataSource} (@Primary): read-write pool for MyBatis-Plus metadata &amp; memory tables.</li>
 *   <li>{@code businessDataSource}: isolated read-only pool with statement_timeout and maxRows guardrails
 *       exclusively for {@code SqlExecuteTool}.</li>
 * </ul>
 */
@Slf4j
@Configuration
public class DataSourceConfig {

    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource")
    public DataSourceProperties metaDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean(name = "metaDataSource")
    @Primary
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource metaDataSource(
            @Qualifier("metaDataSourceProperties") DataSourceProperties props) {
        return props.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
    }

    @Bean(name = "jdbcTemplate")
    @Primary
    public JdbcTemplate metaJdbcTemplate(@Qualifier("metaDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean(name = "businessDataSource")
    public HikariDataSource businessDataSource(
            @Qualifier("metaDataSourceProperties") DataSourceProperties metaProps,
            BusinessDataSourceProperties bizProps) {
        String url = StringUtils.hasText(bizProps.getUrl())
                ? bizProps.getUrl().trim()
                : metaProps.getUrl();
        String username = StringUtils.hasText(bizProps.getUsername())
                ? bizProps.getUsername().trim()
                : metaProps.getUsername();
        String password = bizProps.getPassword() != null && !bizProps.getPassword().isEmpty()
                ? bizProps.getPassword()
                : metaProps.getPassword();
        String driver = StringUtils.hasText(bizProps.getDriverClassName())
                ? bizProps.getDriverClassName().trim()
                : metaProps.determineDriverClassName();

        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("business-readonly-pool");
        ds.setJdbcUrl(url);
        ds.setUsername(username);
        ds.setPassword(password);
        if (StringUtils.hasText(driver)) {
            ds.setDriverClassName(driver);
        }
        ds.setReadOnly(bizProps.isReadOnly());
        ds.setMaximumPoolSize(Math.max(1, bizProps.getMaximumPoolSize()));

        int timeoutMs = Math.max(1000, bizProps.getStatementTimeoutMs());
        if (bizProps.isReadOnly()) {
            ds.setConnectionInitSql(
                    "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY; SET statement_timeout = " + timeoutMs);
        } else {
            ds.setConnectionInitSql("SET statement_timeout = " + timeoutMs);
        }

        log.info("[DataSource] Initialized isolated business datasource: pool={}, readOnly={}, maxPool={}, timeoutMs={}, maxRows={}",
                ds.getPoolName(), bizProps.isReadOnly(), ds.getMaximumPoolSize(), timeoutMs, bizProps.getMaxRows());
        return ds;
    }

    @Bean(name = "businessJdbcTemplate")
    public JdbcTemplate businessJdbcTemplate(
            @Qualifier("businessDataSource") DataSource businessDataSource,
            BusinessDataSourceProperties bizProps) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(businessDataSource);
        jdbcTemplate.setMaxRows(Math.max(1, bizProps.getMaxRows()));
        int timeoutSec = Math.max(1, (bizProps.getStatementTimeoutMs() + 999) / 1000);
        jdbcTemplate.setQueryTimeout(timeoutSec);
        return jdbcTemplate;
    }
}

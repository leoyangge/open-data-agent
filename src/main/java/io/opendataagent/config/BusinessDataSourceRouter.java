package io.opendataagent.config;

import com.zaxxer.hikari.HikariDataSource;
import io.opendataagent.enums.SqlDialect;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.entity.dsl.DslDataSource;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-datasource router for isolated read-only PostgreSQL business databases.
 * <ul>
 *   <li>{@code default} (or null/blank): routes to the default {@code businessJdbcTemplate} and {@code dslTranslator}
 *       from {@code application.yaml}.</li>
 *   <li>Any named {@code datasource_code} registered in {@code dsl_datasource}: lazily initializes an isolated
 *       read-only PostgreSQL Hikari pool with statement_timeout and {@link PostgreSqlTranslator}.</li>
 * </ul>
 */
@Slf4j
@Component
public class BusinessDataSourceRouter {

    public static final String DEFAULT_DATASOURCE = "default";
    public static final String POSTGRESQL_DRIVER = "org.postgresql.Driver";
    private static final DslTranslator SHARED_PG_TRANSLATOR = new PostgreSqlTranslator();

    private final JdbcTemplate defaultBusinessJdbcTemplate;
    private final DslTranslator defaultTranslator;
    private final IDslMetaDataService metaDataService;
    private final Environment environment;

    private final Map<String, RoutedDataSource> dynamicPools = new ConcurrentHashMap<>();

    public BusinessDataSourceRouter(
            @Qualifier("businessJdbcTemplate") JdbcTemplate defaultBusinessJdbcTemplate,
            DslTranslator defaultTranslator,
            IDslMetaDataService metaDataService,
            Environment environment) {
        this.defaultBusinessJdbcTemplate = defaultBusinessJdbcTemplate;
        this.defaultTranslator = defaultTranslator;
        this.metaDataService = metaDataService;
        this.environment = environment;
    }

    public JdbcTemplate resolveJdbcTemplate(String datasourceCode) {
        if (isDefault(datasourceCode)) {
            return defaultBusinessJdbcTemplate;
        }
        return getOrCreate(datasourceCode.trim()).jdbcTemplate();
    }

    public DslTranslator resolveTranslator(String datasourceCode) {
        if (isDefault(datasourceCode)) {
            return defaultTranslator;
        }
        return getOrCreate(datasourceCode.trim()).translator();
    }

    public SqlDialect resolveDialect(String datasourceCode) {
        if (isDefault(datasourceCode)) {
            return defaultTranslator.getDialect();
        }
        DslDataSource meta = metaDataService.getDataSourceByCode(datasourceCode.trim());
        if (meta == null) {
            throw new DataAgentException("未找到已启用的业务数据源配置: " + datasourceCode);
        }
        return resolveDialect(meta);
    }

    /**
     * Lists default + registered dynamic business datasources with credentials masked.
     */
    public List<Map<String, Object>> listConfiguredDataSources() {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("datasourceCode", DEFAULT_DATASOURCE);
        def.put("datasourceName", "Default Business DataSource (application.yaml)");
        def.put("dialect", defaultTranslator.getDialect().getValue());
        def.put("readOnly", true);
        def.put("source", "application.yaml");
        result.add(def);

        List<DslDataSource> rows = metaDataService.getAllEnabledDataSources();
        if (rows != null) {
            for (DslDataSource ds : rows) {
                if (ds == null || DEFAULT_DATASOURCE.equalsIgnoreCase(ds.getDatasourceCode())) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("datasourceCode", ds.getDatasourceCode());
                item.put("datasourceName", ds.getDatasourceName());
                item.put("dialect", resolveDialect(ds).getValue());
                item.put("readOnly", true);
                item.put("maxRows", ds.getMaxRows() != null ? ds.getMaxRows() : 500);
                item.put("statementTimeoutMs", ds.getStatementTimeoutMs() != null ? ds.getStatementTimeoutMs() : 10000);
                item.put("description", ds.getDescription());
                item.put("source", "dsl_datasource");
                item.put("poolInitialized", dynamicPools.containsKey(ds.getDatasourceCode()));
                result.add(item);
            }
        }
        return result;
    }

    /**
     * Evicts and closes all cached dynamic business pools so updated {@code dsl_datasource} rows take effect.
     */
    public int reload() {
        int count = dynamicPools.size();
        closeDynamicPools();
        log.info("[DataSourceRouter] Reloaded dynamic business datasource cache (closed {} pools)", count);
        return count;
    }

    @PreDestroy
    public void closeDynamicPools() {
        for (Map.Entry<String, RoutedDataSource> entry : dynamicPools.entrySet()) {
            try {
                entry.getValue().hikariDataSource().close();
            } catch (Exception e) {
                log.warn("[DataSourceRouter] Failed to close pool {}: {}", entry.getKey(), e.getMessage());
            }
        }
        dynamicPools.clear();
    }

    private RoutedDataSource getOrCreate(String code) {
        return dynamicPools.computeIfAbsent(code, this::buildRoutedDataSource);
    }

    private RoutedDataSource buildRoutedDataSource(String code) {
        DslDataSource cfg = metaDataService.getDataSourceByCode(code);
        if (cfg == null) {
            throw new DataAgentException("未找到已启用的业务数据源配置: " + code);
        }
        String url = resolvePlaceholder(cfg.getJdbcUrl());
        if (!StringUtils.hasText(url)) {
            throw new DataAgentException("业务数据源缺少 jdbc_url: " + code);
        }
        String username = resolvePlaceholder(cfg.getUsername());
        String password = resolvePlaceholder(cfg.getPassword());
        SqlDialect dialect = resolveDialect(cfg);

        if (Boolean.FALSE.equals(cfg.getReadOnly())) {
            log.warn("[DataSourceRouter] Security policy forces readOnly=true for business datasource '{}' (ignoring read_only=false)",
                    code);
        }
        final boolean readOnly = true;
        int maxPool = cfg.getMaxPoolSize() != null && cfg.getMaxPoolSize() > 0 ? cfg.getMaxPoolSize() : 10;
        int timeoutMs = cfg.getStatementTimeoutMs() != null && cfg.getStatementTimeoutMs() >= 1000
                ? cfg.getStatementTimeoutMs() : 10_000;
        int maxRows = cfg.getMaxRows() != null && cfg.getMaxRows() > 0 ? cfg.getMaxRows() : 500;

        if (StringUtils.hasText(cfg.getDriverClassName())
                && !POSTGRESQL_DRIVER.equals(cfg.getDriverClassName().trim())) {
            throw new IllegalArgumentException(
                    "Only PostgreSQL driver (" + POSTGRESQL_DRIVER + ") is permitted for business datasources, got: "
                            + cfg.getDriverClassName().trim());
        }

        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("biz-pool-" + code);
        ds.setJdbcUrl(url);
        if (StringUtils.hasText(username)) {
            ds.setUsername(username);
        }
        if (password != null) {
            ds.setPassword(password);
        }
        ds.setDriverClassName(POSTGRESQL_DRIVER);
        ds.setReadOnly(true);
        ds.setMaximumPoolSize(maxPool);
        ds.setConnectionInitSql(dialect.buildConnectionInitSql(true, timeoutMs));

        JdbcTemplate jdbcTemplate = new JdbcTemplate(ds);
        jdbcTemplate.setMaxRows(maxRows);
        jdbcTemplate.setQueryTimeout(Math.max(1, (timeoutMs + 999) / 1000));

        DslTranslator translator = defaultTranslator != null ? defaultTranslator : createTranslator(dialect);
        log.info("[DataSourceRouter] Initialized dynamic business pool: code={}, dialect={}, readOnly=true, maxRows={}",
                code, dialect.getDisplayName(), maxRows);
        return new RoutedDataSource(ds, jdbcTemplate, dialect, translator);
    }

    static DslTranslator createTranslator(SqlDialect dialect) {
        return SHARED_PG_TRANSLATOR;
    }

    private SqlDialect resolveDialect(DslDataSource cfg) {
        SqlDialect configured = StringUtils.hasText(cfg.getDialect())
                ? SqlDialect.fromValue(cfg.getDialect())
                : defaultTranslator.getDialect();
        return SqlDialect.detectFromJdbcUrl(resolvePlaceholder(cfg.getJdbcUrl()), configured);
    }

    String resolvePlaceholder(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        if (environment != null && raw.contains("${")) {
            return environment.resolvePlaceholders(raw.trim());
        }
        return raw.trim();
    }

    private static boolean isDefault(String datasourceCode) {
        return datasourceCode == null
                || datasourceCode.isBlank()
                || DEFAULT_DATASOURCE.equalsIgnoreCase(datasourceCode.trim());
    }

    private record RoutedDataSource(
            HikariDataSource hikariDataSource,
            JdbcTemplate jdbcTemplate,
            SqlDialect dialect,
            DslTranslator translator) {
    }
}

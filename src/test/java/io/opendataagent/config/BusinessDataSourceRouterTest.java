package io.opendataagent.config;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.entity.dsl.DslDataSource;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BusinessDataSourceRouterTest {

    @Mock
    private JdbcTemplate defaultBizJdbc;

    @Mock
    private IDslMetaDataService metaDataService;

    @Test
    void routesDefaultAndDynamicPostgresMetadataAndRejectsNonPostgres() {
        PostgreSqlTranslator defaultTranslator = new PostgreSqlTranslator();
        MockEnvironment env = new MockEnvironment().withProperty("ERP_PG_PWD", "s3cr3t");

        DslDataSource erpPgDs = new DslDataSource();
        erpPgDs.setDatasourceCode("erp_pg");
        erpPgDs.setDatasourceName("ERP PostgreSQL ReadOnly");
        erpPgDs.setDialect("postgresql");
        erpPgDs.setJdbcUrl("jdbc:postgresql://127.0.0.1:5432/erp_db");
        erpPgDs.setUsername("erp_reader");
        erpPgDs.setPassword("${ERP_PG_PWD}");
        erpPgDs.setReadOnly(true);
        erpPgDs.setMaxRows(300);

        DslDataSource unsupportedMysqlDs = new DslDataSource();
        unsupportedMysqlDs.setDatasourceCode("legacy_mysql");
        unsupportedMysqlDs.setDialect("mysql");
        unsupportedMysqlDs.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/crm_db");

        when(metaDataService.getDataSourceByCode("erp_pg")).thenReturn(erpPgDs);
        when(metaDataService.getDataSourceByCode("legacy_mysql")).thenReturn(unsupportedMysqlDs);
        when(metaDataService.getDataSourceByCode("non_existent_ds")).thenReturn(null);
        when(metaDataService.getAllEnabledDataSources()).thenReturn(List.of(erpPgDs));

        BusinessDataSourceRouter router = new BusinessDataSourceRouter(
                defaultBizJdbc, defaultTranslator, metaDataService, env);

        assertSame(defaultBizJdbc, router.resolveJdbcTemplate(null));
        assertSame(defaultBizJdbc, router.resolveJdbcTemplate("default"));
        assertSame(defaultTranslator, router.resolveTranslator("default"));
        assertEquals(SqlDialect.POSTGRESQL, router.resolveDialect("default"));
        assertEquals(SqlDialect.POSTGRESQL, router.resolveDialect("erp_pg"));
        assertEquals("s3cr3t", router.resolvePlaceholder("${ERP_PG_PWD}"));
        assertInstanceOf(PostgreSqlTranslator.class, BusinessDataSourceRouter.createTranslator(SqlDialect.POSTGRESQL));

        List<Map<String, Object>> listed = router.listConfiguredDataSources();
        assertEquals(2, listed.size());
        assertEquals("default", listed.get(0).get("datasourceCode"));
        assertEquals("erp_pg", listed.get(1).get("datasourceCode"));
        assertEquals("postgresql", listed.get(1).get("dialect"));
        assertFalse(listed.get(1).containsKey("password"));

        assertThrows(IllegalArgumentException.class, () -> router.resolveDialect("legacy_mysql"));
        assertThrows(DataAgentException.class, () -> router.resolveDialect("non_existent_ds"));
    }
}

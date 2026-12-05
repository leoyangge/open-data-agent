package io.opendataagent.config;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.exception.DataAgentException;
import io.opendataagent.model.entity.dsl.DslDataSource;
import io.opendataagent.semantic.metadata.IDslMetaDataService;
import io.opendataagent.semantic.translator.MySqlTranslator;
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
    void routesDefaultAndDynamicMysqlMetadataWithoutExposingSecrets() {
        PostgreSqlTranslator defaultTranslator = new PostgreSqlTranslator();
        MockEnvironment env = new MockEnvironment().withProperty("ERP_MYSQL_PWD", "s3cr3t");

        DslDataSource mysqlDs = new DslDataSource();
        mysqlDs.setDatasourceCode("erp_mysql");
        mysqlDs.setDatasourceName("ERP MySQL ReadOnly");
        mysqlDs.setDialect("mysql");
        mysqlDs.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/erp_db");
        mysqlDs.setUsername("erp_reader");
        mysqlDs.setPassword("${ERP_MYSQL_PWD}");
        mysqlDs.setReadOnly(true);
        mysqlDs.setMaxRows(300);

        when(metaDataService.getDataSourceByCode("erp_mysql")).thenReturn(mysqlDs);
        when(metaDataService.getAllEnabledDataSources()).thenReturn(List.of(mysqlDs));

        BusinessDataSourceRouter router = new BusinessDataSourceRouter(
                defaultBizJdbc, defaultTranslator, metaDataService, env);

        assertSame(defaultBizJdbc, router.resolveJdbcTemplate(null));
        assertSame(defaultBizJdbc, router.resolveJdbcTemplate("default"));
        assertSame(defaultTranslator, router.resolveTranslator("default"));
        assertEquals(SqlDialect.POSTGRESQL, router.resolveDialect("default"));
        assertEquals(SqlDialect.MYSQL, router.resolveDialect("erp_mysql"));
        assertEquals("s3cr3t", router.resolvePlaceholder("${ERP_MYSQL_PWD}"));
        assertInstanceOf(MySqlTranslator.class, BusinessDataSourceRouter.createTranslator(SqlDialect.MYSQL));

        List<Map<String, Object>> listed = router.listConfiguredDataSources();
        assertEquals(2, listed.size());
        assertEquals("default", listed.get(0).get("datasourceCode"));
        assertEquals("erp_mysql", listed.get(1).get("datasourceCode"));
        assertEquals("mysql", listed.get(1).get("dialect"));
        assertFalse(listed.get(1).containsKey("password"));

        assertThrows(DataAgentException.class, () -> router.resolveDialect("non_existent_ds"));
    }
}

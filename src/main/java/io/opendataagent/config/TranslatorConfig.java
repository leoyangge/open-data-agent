package io.opendataagent.config;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.model.dto.dsl.SemanticTimeRange;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.ZoneId;

@Configuration
public class TranslatorConfig {

    @Value("${dsl.translator.dialect:${dsl.dialect:postgresql}}")
    private String dialect;

    @Value("${dsl.time.zone:Asia/Shanghai}")
    private String timeZone;

    @Bean
    public DslTranslator dslTranslator() {
        SqlDialect.fromValue(dialect);
        if (timeZone != null && !timeZone.isBlank()) {
            SemanticTimeRange.setDefaultZoneId(ZoneId.of(timeZone.trim()));
        }
        return new PostgreSqlTranslator();
    }
}

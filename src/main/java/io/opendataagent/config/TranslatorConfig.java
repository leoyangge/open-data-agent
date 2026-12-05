package io.opendataagent.config;

import io.opendataagent.enums.SqlDialect;
import io.opendataagent.semantic.translator.DslTranslator;
import io.opendataagent.semantic.translator.MySqlTranslator;
import io.opendataagent.semantic.translator.PostgreSqlTranslator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class TranslatorConfig {

    @Value("${dsl.translator.dialect:postgresql}")
    private String dialect;

    @Bean
    public DslTranslator dslTranslator() {
        SqlDialect sqlDialect = SqlDialect.fromValue(dialect);
        return switch (sqlDialect) {
            case POSTGRESQL -> new PostgreSqlTranslator();
            case MYSQL -> new MySqlTranslator();
        };
    }
}

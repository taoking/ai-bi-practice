package org.aibi.common.persistence;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.convert.JdbcCustomConversions;
import org.springframework.data.jdbc.core.dialect.JdbcDialect;
import org.springframework.data.jdbc.repository.config.JdbcConfiguration;

/**
 * Adds the shared {@code jsonb} converters (ADR-005 rule 7) to Spring Data JDBC. Boot's own
 * {@code JdbcCustomConversions} bean backs off when this one exists; the store conversions of the dialect are
 * built the way Spring Data does it, through its public {@link JdbcConfiguration#createCustomConversions}.
 * Add further shared converters here, not in modules.
 */
@Configuration(proxyBeanMethods = false)
public class JdbcConversionsConfig {

    @Bean
    JdbcCustomConversions jdbcCustomConversions(JdbcDialect dialect) {
        return JdbcConfiguration.createCustomConversions(dialect, JsonbConverters.all());
    }
}

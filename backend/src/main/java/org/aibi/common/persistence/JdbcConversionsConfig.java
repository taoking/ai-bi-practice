package org.aibi.common.persistence;

import java.util.List;

import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.convert.JdbcCustomConversions;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;

/**
 * Adds the shared {@code jsonb} converters (ADR-005 rule 7) to Spring Data JDBC. Boot's own
 * {@code JdbcCustomConversions} bean backs off when this one exists; the store conversions of the dialect are
 * built exactly as Spring Data does it, through {@link AbstractJdbcConfiguration#jdbcCustomConversions()}.
 * Add further shared converters here, not in modules.
 */
@Configuration(proxyBeanMethods = false)
public class JdbcConversionsConfig {

    @Bean
    JdbcCustomConversions jdbcCustomConversions(ApplicationContext context) {
        AbstractJdbcConfiguration defaults = new AbstractJdbcConfiguration() {
            @Override
            protected List<?> userConverters() {
                return JsonbConverters.all();
            }
        };
        defaults.setApplicationContext(context);
        return defaults.jdbcCustomConversions();
    }
}

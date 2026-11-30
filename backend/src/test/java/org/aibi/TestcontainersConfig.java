package org.aibi;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Fresh postgres:18.7 metadata database for integration tests (ADR-001).
 *
 * <p>The container is wired in through the same {@code BI_DB_*} variables production uses, not
 * {@code @ServiceConnection}, so tests exercise application.yml and the startup validation of
 * {@code MetadbProperties}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfig {

    @Bean
    PostgreSQLContainer metadb() {
        return new PostgreSQLContainer("postgres:18.7");
    }

    @Bean
    DynamicPropertyRegistrar metadbProperties(PostgreSQLContainer metadb) {
        return registry -> {
            registry.add("BI_DB_URL", metadb::getJdbcUrl);
            registry.add("BI_DB_USERNAME", metadb::getUsername);
            registry.add("BI_DB_PASSWORD", metadb::getPassword);
        };
    }
}

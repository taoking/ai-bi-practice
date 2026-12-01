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

    /** The initial admin every integration test context gets (PRD US-01). */
    public static final String ADMIN_USERNAME = "admin";
    public static final String ADMIN_PASSWORD = "Admin-pass-1";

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
            // The database starts empty, so AdminBootstrap needs these (PRD US-01).
            registry.add("BI_ADMIN_USERNAME", () -> ADMIN_USERNAME);
            registry.add("BI_ADMIN_PASSWORD", () -> ADMIN_PASSWORD);
        };
    }
}

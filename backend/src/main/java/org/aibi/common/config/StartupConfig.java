package org.aibi.common.config;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.AbstractDependsOnBeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration validation at startup (架构 §2.11): required settings are checked before anything
 * uses them, and a missing one stops the application with a message that names the variable.
 *
 * <p>Pattern for later issues: put settings in a {@code @Validated @ConfigurationProperties} record and
 * register it here (or in the owning module) with {@code @EnableConfigurationProperties}.
 *
 * <p>Startup order of §2.11: configuration validation → metadb account self-check → Flyway → the rest.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MetadbProperties.class)
public class StartupConfig {

    /**
     * Makes the DataSource, and therefore Flyway, wait for {@link MetadbProperties} validation, so a
     * missing {@code BI_DB_*} variable is reported by name instead of as a connection failure.
     */
    @Bean
    static AbstractDependsOnBeanFactoryPostProcessor dataSourceDependsOnMetadbProperties() {
        return new AbstractDependsOnBeanFactoryPostProcessor(DataSource.class, MetadbProperties.class) {
        };
    }

    /** Runs the account self-check with Flyway's own connection settings, right before migrating. */
    @Bean
    FlywayMigrationStrategy metadbRoleCheckBeforeMigration() {
        return flyway -> {
            MetadbRoleCheck.run(flyway.getConfiguration().getDataSource());
            flyway.migrate();
        };
    }
}

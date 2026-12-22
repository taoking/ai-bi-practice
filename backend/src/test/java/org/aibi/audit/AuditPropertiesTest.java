package org.aibi.audit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;

/** 架构 §4.1: {@code BI_AUDIT_RETENTION_DAYS}, set as the variable so that application.yml is covered too. */
class AuditPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(Properties.class);

    @Test
    void defaultsTo365Days() {
        runner.run(context -> {
            assertThat(context.getBean(AuditProperties.class).retention()).hasDays(365);
            assertThat(context.getBean(AuditProperties.class).keepsForever()).isFalse();
        });
    }

    @Test
    void zeroKeepsForever() {
        runner.withPropertyValues("BI_AUDIT_RETENTION_DAYS=0")
                .run(context -> assertThat(context.getBean(AuditProperties.class).keepsForever()).isTrue());
    }

    @ParameterizedTest
    @ValueSource(ints = {30, 3650})
    void acceptsTheLimits(int days) {
        runner.withPropertyValues("BI_AUDIT_RETENTION_DAYS=" + days).run(context -> {
            assertThat(context.getBean(AuditProperties.class).retentionDays()).isEqualTo(days);
            assertThat(context.getBean(AuditProperties.class).keepsForever()).isFalse();
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1, 29, 3651})
    void otherValuesStopStartupNamingTheVariable(int days) {
        runner.withPropertyValues("BI_AUDIT_RETENTION_DAYS=" + days).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_AUDIT_RETENTION_DAYS");
        });
    }

    /** Not {@link AuditConfig}: the schedule is covered by {@link AuditPurgeJobIT}. */
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AuditProperties.class)
    static class Properties {
    }
}

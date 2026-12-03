package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;

/** {@code BI_QUERY_TIMEOUT_SECONDS} (架构 §4.1): default 30, 1 to 300, otherwise startup fails naming it. */
class QueryPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(QueryConfig.class);

    @Test
    void defaultsToThirtySeconds() {
        runner.run(context -> assertThat(context.getBean(QueryProperties.class).timeout()).isEqualTo(Duration.ofSeconds(30)));
    }

    @Test
    void acceptsTheRange() {
        runner.withPropertyValues("bi.query.timeout-seconds=300")
                .run(context -> assertThat(context.getBean(QueryProperties.class).timeoutSeconds()).isEqualTo(300));
    }

    @Test
    void outOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "301"}) {
            runner.withPropertyValues("bi.query.timeout-seconds=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_QUERY_TIMEOUT_SECONDS");
            });
        }
    }
}

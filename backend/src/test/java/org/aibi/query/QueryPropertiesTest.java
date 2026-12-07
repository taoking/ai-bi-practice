package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;

/**
 * 架构 §4.1: {@code BI_QUERY_TIMEOUT_SECONDS} default 30, 1 to 300; {@code BI_QUERY_MAX_ROWS} default 10000, 1 to
 * 100000; {@code BI_FIELD_VALUES_LIMIT} default 1000, 1 to 100000. Out of range stops startup naming the variable.
 */
class QueryPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(QueryConfig.class);

    @Test
    void defaultsToThirtySecondsTenThousandRowsAndOneThousandFieldValues() {
        runner.run(context -> {
            QueryProperties properties = context.getBean(QueryProperties.class);
            assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(30));
            assertThat(properties.maxRows()).isEqualTo(10000);
            assertThat(properties.fieldValuesLimit()).isEqualTo(1000);
        });
    }

    @Test
    void acceptsTheRange() {
        runner.withPropertyValues("bi.query.timeout-seconds=300", "bi.query.max-rows=100000",
                        "bi.query.field-values-limit=100000")
                .run(context -> {
                    assertThat(context.getBean(QueryProperties.class).timeoutSeconds()).isEqualTo(300);
                    assertThat(context.getBean(QueryProperties.class).maxRows()).isEqualTo(100000);
                    assertThat(context.getBean(QueryProperties.class).fieldValuesLimit()).isEqualTo(100000);
                });
        runner.withPropertyValues("bi.query.timeout-seconds=1", "bi.query.max-rows=1",
                        "bi.query.field-values-limit=1")
                .run(context -> {
                    assertThat(context.getBean(QueryProperties.class).timeoutSeconds()).isEqualTo(1);
                    assertThat(context.getBean(QueryProperties.class).maxRows()).isEqualTo(1);
                    assertThat(context.getBean(QueryProperties.class).fieldValuesLimit()).isEqualTo(1);
                });
    }

    @Test
    void timeoutOutOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "301"}) {
            runner.withPropertyValues("bi.query.timeout-seconds=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_QUERY_TIMEOUT_SECONDS");
            });
        }
    }

    @Test
    void maxRowsOutOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "100001"}) {
            runner.withPropertyValues("bi.query.max-rows=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_QUERY_MAX_ROWS");
            });
        }
    }

    @Test
    void fieldValuesLimitOutOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "100001"}) {
            runner.withPropertyValues("bi.query.field-values-limit=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_FIELD_VALUES_LIMIT");
            });
        }
    }
}

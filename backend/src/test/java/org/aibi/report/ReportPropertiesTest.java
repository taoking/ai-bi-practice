package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;

/**
 * 架构 §4.1: {@code BI_REPORT_MAX_CELLS} default 100000 (1..100000), {@code BI_REPORT_MAX_CONCURRENT} default 4
 * (1..100), {@code BI_REPORT_MAX_CONCURRENT_PER_DATASOURCE} default 2 (1..100). Out of range stops startup naming the
 * environment variable.
 */
class ReportPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(ReportConfig.class);

    @Test
    void defaultsMatchArchitectureSpec() {
        runner.run(context -> {
            ReportProperties properties = context.getBean(ReportProperties.class);
            assertThat(properties.maxCells()).isEqualTo(100_000);
            assertThat(properties.maxConcurrent()).isEqualTo(4);
            assertThat(properties.maxConcurrentPerDatasource()).isEqualTo(2);
        });
    }

    @Test
    void acceptsBoundaryValues() {
        runner.withPropertyValues("bi.report.max-cells=1", "bi.report.max-concurrent=1",
                        "bi.report.max-concurrent-per-datasource=1")
                .run(context -> {
                    ReportProperties properties = context.getBean(ReportProperties.class);
                    assertThat(properties.maxCells()).isEqualTo(1);
                    assertThat(properties.maxConcurrent()).isEqualTo(1);
                    assertThat(properties.maxConcurrentPerDatasource()).isEqualTo(1);
                });
        runner.withPropertyValues("bi.report.max-cells=100000", "bi.report.max-concurrent=100",
                        "bi.report.max-concurrent-per-datasource=100")
                .run(context -> {
                    ReportProperties properties = context.getBean(ReportProperties.class);
                    assertThat(properties.maxCells()).isEqualTo(100_000);
                    assertThat(properties.maxConcurrent()).isEqualTo(100);
                    assertThat(properties.maxConcurrentPerDatasource()).isEqualTo(100);
                });
    }

    @Test
    void maxCellsOutOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "100001"}) {
            runner.withPropertyValues("bi.report.max-cells=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_REPORT_MAX_CELLS");
            });
        }
    }

    @Test
    void maxConcurrentOutOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "101"}) {
            runner.withPropertyValues("bi.report.max-concurrent=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("BI_REPORT_MAX_CONCURRENT");
            });
        }
    }

    @Test
    void maxConcurrentPerDatasourceOutOfRangeStopsStartupNamingTheVariable() {
        for (String value : new String[] {"0", "101"}) {
            runner.withPropertyValues("bi.report.max-concurrent-per-datasource=" + value).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).rootCause()
                        .hasMessageContaining("BI_REPORT_MAX_CONCURRENT_PER_DATASOURCE");
            });
        }
    }
}

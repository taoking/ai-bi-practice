package org.aibi.report;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * Report rendering limits (PRD US-97, CR-008 §5.6, 架构 §4.1). {@code application.yml} maps the {@code BI_REPORT_*}
 * environment variables; an out-of-range value stops the application at startup naming the variable.
 *
 * @param maxCells                   {@code BI_REPORT_MAX_CELLS}: maximum {@code rowCount × columnCount} of one rendered
 *                                   report (1 to 100000)
 * @param maxConcurrent              {@code BI_REPORT_MAX_CONCURRENT}: maximum reports rendering at the same time across
 *                                   the whole application (1 to 100)
 * @param maxConcurrentPerDatasource {@code BI_REPORT_MAX_CONCURRENT_PER_DATASOURCE}: maximum concurrent reports per
 *                                   datasource (1 to 100); capped at runtime by {@code max(1, BI_POOL_MAX_SIZE - 1)}
 */
@Validated
@ConfigurationProperties("bi.report")
public record ReportProperties(
        @DefaultValue("100000")
        @Min(value = 1, message = "BI_REPORT_MAX_CELLS 必须在 1～100000 之间")
        @Max(value = 100000, message = "BI_REPORT_MAX_CELLS 必须在 1～100000 之间")
        int maxCells,
        @DefaultValue("4")
        @Min(value = 1, message = "BI_REPORT_MAX_CONCURRENT 必须在 1～100 之间")
        @Max(value = 100, message = "BI_REPORT_MAX_CONCURRENT 必须在 1～100 之间")
        int maxConcurrent,
        @DefaultValue("2")
        @Min(value = 1, message = "BI_REPORT_MAX_CONCURRENT_PER_DATASOURCE 必须在 1～100 之间")
        @Max(value = 100, message = "BI_REPORT_MAX_CONCURRENT_PER_DATASOURCE 必须在 1～100 之间")
        int maxConcurrentPerDatasource) {
}

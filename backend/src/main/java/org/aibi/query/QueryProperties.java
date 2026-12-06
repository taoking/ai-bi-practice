package org.aibi.query;

import java.time.Duration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Query settings (架构 §4.1). application.yml maps the {@code BI_*} variables; an out-of-range value stops the
 * application at startup with a message naming the variable.
 *
 * @param timeoutSeconds   {@code BI_QUERY_TIMEOUT_SECONDS}: statement timeout of every query (US-26)
 * @param maxRows          {@code BI_QUERY_MAX_ROWS}: the most rows any query returns (US-25). A spec's {@code limit}
 *                         above it is rejected (R11); the default row counts of the entries are capped by it
 *                         ({@link org.aibi.query.request.RowLimits})
 * @param fieldValuesLimit {@code BI_FIELD_VALUES_LIMIT}: the most distinct values returned by field values / dashboard
 *                         filter values endpoints (US-35), also capped by {@code maxRows}
 */
@Validated
@ConfigurationProperties("bi.query")
public record QueryProperties(
        @DefaultValue("30")
        @Min(value = 1, message = "BI_QUERY_TIMEOUT_SECONDS 必须在 1～300 之间")
        @Max(value = 300, message = "BI_QUERY_TIMEOUT_SECONDS 必须在 1～300 之间")
        int timeoutSeconds,
        @DefaultValue("10000")
        @Min(value = 1, message = "BI_QUERY_MAX_ROWS 必须在 1～100000 之间")
        @Max(value = 100000, message = "BI_QUERY_MAX_ROWS 必须在 1～100000 之间")
        int maxRows,
        @DefaultValue("1000")
        @Min(value = 1, message = "BI_FIELD_VALUES_LIMIT 必须在 1～100000 之间")
        @Max(value = 100000, message = "BI_FIELD_VALUES_LIMIT 必须在 1～100000 之间")
        int fieldValuesLimit) {

    public Duration timeout() {
        return Duration.ofSeconds(timeoutSeconds);
    }
}

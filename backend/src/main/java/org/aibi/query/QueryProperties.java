package org.aibi.query;

import java.time.Duration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Query settings (架构 §4.1). application.yml maps the {@code BI_*} variables; an out-of-range value stops the
 * application at startup with a message naming the variable. {@code BI_QUERY_MAX_ROWS} and
 * {@code BI_FIELD_VALUES_LIMIT} join when the spec validation and field values need them (Sprint 3).
 *
 * @param timeoutSeconds {@code BI_QUERY_TIMEOUT_SECONDS}: statement timeout of every query (US-26)
 */
@Validated
@ConfigurationProperties("bi.query")
public record QueryProperties(
        @DefaultValue("30")
        @Min(value = 1, message = "BI_QUERY_TIMEOUT_SECONDS 必须在 1～300 之间")
        @Max(value = 300, message = "BI_QUERY_TIMEOUT_SECONDS 必须在 1～300 之间")
        int timeoutSeconds) {

    public Duration timeout() {
        return Duration.ofSeconds(timeoutSeconds);
    }
}

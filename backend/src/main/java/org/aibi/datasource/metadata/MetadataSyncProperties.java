package org.aibi.datasource.metadata;

import java.time.Duration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Settings of metadata sync (PRD US-16, 架构 §4.1). application.yml maps the {@code BI_*} variables; an out-of-range
 * value stops the application at startup with a message naming the variable.
 *
 * @param timeoutSeconds {@code BI_SYNC_TIMEOUT_SECONDS}: longest run of one sync, also the statement timeout
 * @param maxTables      {@code BI_SYNC_MAX_TABLES}: more tables than this are cut off and the result marked truncated
 */
@Validated
@ConfigurationProperties("bi.datasource.sync")
public record MetadataSyncProperties(
        @DefaultValue("120")
        @Min(value = 1, message = "BI_SYNC_TIMEOUT_SECONDS 必须在 1～600 之间")
        @Max(value = 600, message = "BI_SYNC_TIMEOUT_SECONDS 必须在 1～600 之间")
        int timeoutSeconds,
        @DefaultValue("5000")
        @Min(value = 1, message = "BI_SYNC_MAX_TABLES 必须在 1～100000 之间")
        @Max(value = 100000, message = "BI_SYNC_MAX_TABLES 必须在 1～100000 之间")
        int maxTables) {

    /** Grace period after the timeout before a {@code RUNNING} row counts as abandoned (数据模型 §3.3). */
    static final int STALE_MARGIN_SECONDS = 30;

    public Duration timeout() {
        return Duration.ofSeconds(timeoutSeconds);
    }

    /**
     * {@code BI_SYNC_TIMEOUT_SECONDS + 30}: a {@code RUNNING} sync older than this was left behind (by a restart, or
     * a task that never came back) and may be taken over; it is shown as {@code FAILED} (数据模型 §3.3).
     */
    public long staleSeconds() {
        return (long) timeoutSeconds + STALE_MARGIN_SECONDS;
    }
}

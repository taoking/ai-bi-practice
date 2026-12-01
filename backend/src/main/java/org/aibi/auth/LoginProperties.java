package org.aibi.auth;

import java.time.Duration;

import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Login rate limit settings (PRD US-04, 架构 §4.1): {@code BI_LOGIN_MAX_FAILURES_PER_USER_IP} (5),
 * {@code BI_LOGIN_MAX_FAILURES_PER_IP} (20), {@code BI_LOGIN_WINDOW_MINUTES} (15).
 */
@Validated
@ConfigurationProperties("bi.login")
record LoginProperties(
        @Min(value = 1, message = "BI_LOGIN_MAX_FAILURES_PER_USER_IP 至少为 1") int maxFailuresPerUserIp,
        @Min(value = 1, message = "BI_LOGIN_MAX_FAILURES_PER_IP 至少为 1") int maxFailuresPerIp,
        @Min(value = 1, message = "BI_LOGIN_WINDOW_MINUTES 至少为 1") int windowMinutes) {

    Duration window() {
        return Duration.ofMinutes(windowMinutes);
    }
}

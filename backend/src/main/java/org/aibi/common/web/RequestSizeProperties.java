package org.aibi.common.web;

import jakarta.validation.constraints.Positive;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code BI_MAX_REQUEST_BYTES} (架构 §4.1): the largest request body the backend reads, default 1 MB (PRD §2.4).
 * Nginx allows 2 MB, so bodies between the two limits get the backend's JSON 413.
 */
@Validated
@ConfigurationProperties("bi.web")
public record RequestSizeProperties(@Positive long maxRequestBytes) {
}

package org.aibi.audit;

import java.time.Duration;

import jakarta.validation.constraints.AssertTrue;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Settings of the audit log (PRD US-93, 架构 §4.1). An out-of-range value stops the application at startup with a
 * message naming the variable.
 *
 * @param retentionDays {@code BI_AUDIT_RETENTION_DAYS}: older rows are deleted by {@link AuditPurgeJob};
 *                      {@code 0} keeps them forever
 */
@Validated
@ConfigurationProperties("bi.audit")
record AuditProperties(@DefaultValue("365") int retentionDays) {

    private static final int KEEP_FOREVER = 0;
    private static final int MIN_DAYS = 30;
    private static final int MAX_DAYS = 3650;

    @AssertTrue(message = "BI_AUDIT_RETENTION_DAYS 必须是 0（永久保留）或在 30～3650 之间")
    boolean isRetentionDaysInRange() {
        return retentionDays == KEEP_FOREVER || retentionDays >= MIN_DAYS && retentionDays <= MAX_DAYS;
    }

    boolean keepsForever() {
        return retentionDays == KEEP_FOREVER;
    }

    Duration retention() {
        return Duration.ofDays(retentionDays);
    }
}

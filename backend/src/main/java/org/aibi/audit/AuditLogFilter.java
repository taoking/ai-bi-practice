package org.aibi.audit;

import java.time.Instant;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditTargetType;

/**
 * Filters of {@code GET /api/audit-logs}, combined with AND; {@code null} means no restriction.
 *
 * @param from inclusive
 * @param to   exclusive
 */
record AuditLogFilter(AuditAction action, AuditTargetType targetType, Long targetId, Instant from, Instant to) {
}

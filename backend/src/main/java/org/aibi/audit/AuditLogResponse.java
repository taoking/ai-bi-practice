package org.aibi.audit;

import java.time.Instant;
import java.util.Map;

import org.aibi.common.audit.AuditActorType;
import org.aibi.common.security.Role;

/**
 * openapi {@code AuditLog}. {@code action} and {@code target.type} are the strings of the database, not enums: after
 * a rollback to an older version the table can hold values that version does not know (架构 §2.13.4).
 *
 * @param target {@code null} for actions without an object
 */
record AuditLogResponse(long id, Instant occurredAt, String action, Actor actor, Target target, String clientIp,
        String requestId, Map<String, Object> details) {

    /** openapi {@code AuditActor}: {@code id} and {@code role} are set exactly when {@code type} is {@code USER}. */
    record Actor(AuditActorType type, Long id, String username, Role role) {
    }

    /** openapi {@code AuditTarget}. */
    record Target(String type, long id, String name) {
    }
}

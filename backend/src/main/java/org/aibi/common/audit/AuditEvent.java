package org.aibi.common.audit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One row of the audit log to be written (架构 §2.13.1).
 *
 * @param targetType the object acted on; type, ID and name are all set or all {@code null}
 * @param targetName the name at that time: the new one after a rename, the last one of a deleted object
 * @param details    only the keys listed for the action in {@code AuditLog.details} of openapi.yaml, never a request
 *                   body or an entity; empty when there are none. The map is copied, nested values are not
 * @param origin     {@code null} to let the recorder capture it from the current request
 */
public record AuditEvent(AuditAction action, AuditTargetType targetType, Long targetId, String targetName,
        Map<String, Object> details, AuditOrigin origin) {

    public AuditEvent {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(details, "details");
        boolean hasTarget = targetType != null;
        if (hasTarget != (targetId != null) || hasTarget != (targetName != null)) {
            throw new IllegalArgumentException("target type, ID and name must be all set or all null: " + action);
        }
        // Not Map.copyOf: it loses the key order and rejects null values.
        details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    public static AuditEvent of(AuditAction action, AuditTargetType targetType, long targetId, String targetName,
            Map<String, Object> details) {
        return new AuditEvent(action, Objects.requireNonNull(targetType, "targetType"), targetId, targetName, details,
                null);
    }

    public static AuditEvent withoutTarget(AuditAction action, Map<String, Object> details) {
        return new AuditEvent(action, null, null, null, details, null);
    }

    public AuditEvent withOrigin(AuditOrigin origin) {
        return new AuditEvent(action, targetType, targetId, targetName, details, origin);
    }

    /** Leaves out {@code details}, so they cannot end up in a log or an exception message (架构 §2.10). */
    @Override
    public String toString() {
        return "AuditEvent[action=" + action + ", targetType=" + targetType + ", targetId=" + targetId
                + ", targetName=" + targetName + ", details=***, origin=" + origin + "]";
    }
}

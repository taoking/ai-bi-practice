package org.aibi.common.audit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;

/**
 * The audit event of saving the visibility of a chart, dashboard or report, with exactly the keys openapi
 * {@code AuditLog.details} lists, all of them always (按人可见范围设计 §4.5).
 */
public final class VisibilityAudit {

    /** Users listed by name; the counts are complete. */
    static final int MAX_LISTED_USERS = 50;

    private VisibilityAudit() {
    }

    /**
     * @param action        one of the three {@code *_VISIBILITY_CHANGED}
     * @param from,to       the visibility before and after, of the enum of the resource
     * @param added,removed usernames by user ID; without users deleted before they could be locked
     */
    public static AuditEvent changed(AuditAction action, AuditTargetType targetType, long targetId, String targetName,
            Enum<?> from, Enum<?> to, SortedMap<Long, String> added, SortedMap<Long, String> removed) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("visibilityFrom", from.name());
        details.put("visibilityTo", to.name());
        details.put("addedUsers", listed(added));
        details.put("removedUsers", listed(removed));
        details.put("addedCount", added.size());
        details.put("removedCount", removed.size());
        return AuditEvent.of(action, targetType, targetId, targetName, details);
    }

    private static List<Map<String, Object>> listed(SortedMap<Long, String> users) {
        return users.entrySet().stream().limit(MAX_LISTED_USERS)
                .map(user -> Map.<String, Object>of("id", user.getKey(), "username", user.getValue()))
                .toList();
    }
}

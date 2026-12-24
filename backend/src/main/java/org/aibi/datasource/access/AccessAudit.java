package org.aibi.datasource.access;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.user.api.LockedUser;

/** The audit event of saving grants, with exactly the keys openapi {@code AuditLog.details} lists, all of them always. */
final class AccessAudit {

    /** Users listed by name; the counts are complete. */
    static final int MAX_LISTED_USERS = 50;

    private AccessAudit() {
    }

    /** @param added,removed by ID, ascending */
    static AuditEvent changed(long datasourceId, String datasourceName, DatasourceAccessMode from,
            DatasourceAccessMode to, List<LockedUser> added, List<LockedUser> removed) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("accessModeFrom", from.name());
        details.put("accessModeTo", to.name());
        details.put("addedUsers", listed(added));
        details.put("removedUsers", listed(removed));
        details.put("addedCount", added.size());
        details.put("removedCount", removed.size());
        return AuditEvent.of(AuditAction.DATASOURCE_ACCESS_CHANGED, AuditTargetType.DATASOURCE, datasourceId,
                datasourceName, details);
    }

    private static List<Map<String, Object>> listed(List<LockedUser> users) {
        return users.stream().limit(MAX_LISTED_USERS)
                .map(user -> Map.<String, Object>of("id", user.id(), "username", user.username()))
                .toList();
    }
}

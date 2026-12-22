package org.aibi.datasource.metadata;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditTargetType;

/**
 * The audit events of one sync, with exactly the keys openapi {@code AuditLog.details} lists. The name and the origin
 * are taken before the sync starts, so both rows carry the same ones: also when the datasource is renamed meanwhile,
 * and on the background thread, which knows neither the user nor the request.
 */
record SyncAudit(long datasourceId, String datasourceName, Trigger trigger, AuditOrigin origin) {

    /** openapi {@code trigger}: the sync endpoint, or the first sync after a datasource was created. */
    enum Trigger {
        MANUAL,
        AUTO
    }

    SyncAudit {
        Objects.requireNonNull(datasourceName, "datasourceName");
        Objects.requireNonNull(trigger, "trigger");
        // Without one the recorder would capture it itself, on whatever thread the sync runs.
        Objects.requireNonNull(origin, "origin");
    }

    AuditEvent started(long runId) {
        return event(AuditAction.DATASOURCE_SYNC_STARTED, details(runId));
    }

    AuditEvent succeeded(long runId, MetadataSnapshot snapshot) {
        Map<String, Object> details = details(runId);
        details.put("result", SyncStatus.SUCCEEDED.name());
        details.put("tableCount", snapshot.tables().size());
        details.put("columnCount", snapshot.columnCount());
        details.put("truncated", snapshot.truncated());
        return event(AuditAction.DATASOURCE_SYNC_FINISHED, details);
    }

    /** @param cause as in the log line {@code metadata.sync failed}; never the database's own text */
    AuditEvent failed(long runId, String cause) {
        Map<String, Object> details = details(runId);
        details.put("result", SyncStatus.FAILED.name());
        details.put("cause", cause);
        return event(AuditAction.DATASOURCE_SYNC_FINISHED, details);
    }

    private Map<String, Object> details(long runId) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("trigger", trigger.name());
        details.put("runId", runId);
        return details;
    }

    private AuditEvent event(AuditAction action, Map<String, Object> details) {
        return AuditEvent.of(action, AuditTargetType.DATASOURCE, datasourceId, datasourceName, details)
                .withOrigin(origin);
    }
}

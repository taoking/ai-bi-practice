package org.aibi.datasource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditTargetType;

/**
 * The audit events of datasource management, with exactly the keys openapi {@code AuditLog.details} lists. Neither the
 * password nor its ciphertext or length ever goes in; a password entered again only shows as a changed field.
 */
final class DatasourceAudit {

    private DatasourceAudit() {
    }

    static AuditEvent created(Datasource saved) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("type", saved.type().name());
        details.put("host", saved.host());
        details.put("port", saved.port());
        details.put("database", saved.databaseName());
        details.put("username", saved.username());
        details.put("privilegeLevel", saved.privilegeLevel().name());
        return event(AuditAction.DATASOURCE_CREATED, saved, details);
    }

    /** @param passwordEntered whether the request carried a password, the same one as before included */
    static AuditEvent updated(Datasource before, Datasource after, boolean passwordEntered) {
        List<String> changedFields = new ArrayList<>();
        Map<String, Object> changes = new LinkedHashMap<>();
        // Free text: only that it changed (CR-005 §3.3). The new name is the target name.
        if (!before.name().equals(after.name())) {
            changedFields.add("name");
        }
        if (!Objects.equals(before.description(), after.description())) {
            changedFields.add("description");
        }
        compare("host", before.host(), after.host(), changedFields, changes);
        compare("port", before.port(), after.port(), changedFields, changes);
        compare("database", before.databaseName(), after.databaseName(), changedFields, changes);
        compare("username", before.username(), after.username(), changedFields, changes);
        if (passwordEntered) {
            changedFields.add("password");
        }
        compare("timezone", before.timezone(), after.timezone(), changedFields, changes);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("changedFields", changedFields);
        if (!changes.isEmpty()) {
            details.put("changes", changes);
        }
        return event(AuditAction.DATASOURCE_UPDATED, after, details);
    }

    static AuditEvent writeRiskAcknowledged(Datasource saved) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("privilegeLevel", saved.privilegeLevel().name());
        details.put("findingCount", saved.privilegeFindings().items().size());
        return event(AuditAction.DATASOURCE_WRITE_RISK_ACKNOWLEDGED, saved, details);
    }

    static AuditEvent deleted(Datasource last) {
        return event(AuditAction.DATASOURCE_DELETED, last, Map.of("type", last.type().name()));
    }

    private static void compare(String field, Object from, Object to, List<String> changedFields,
            Map<String, Object> changes) {
        if (!from.equals(to)) {
            changedFields.add(field);
            changes.put(field, Map.of("from", from, "to", to));
        }
    }

    private static AuditEvent event(AuditAction action, Datasource target, Map<String, Object> details) {
        return AuditEvent.of(action, AuditTargetType.DATASOURCE, target.id(), target.name(), details);
    }
}

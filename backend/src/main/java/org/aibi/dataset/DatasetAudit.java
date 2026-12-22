package org.aibi.dataset;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.audit.SqlFingerprint;
import org.aibi.query.spi.DatasetKind;

/**
 * The audit events of dataset management, with exactly the keys openapi {@code AuditLog.details} lists. SQL text never
 * goes in, only its length and fingerprint (CR-005 §3.4); of free text only that it changed.
 */
final class DatasetAudit {

    private DatasetAudit() {
    }

    static AuditEvent created(Dataset saved) {
        Map<String, Object> details = kindAndDatasource(saved);
        if (saved.kind() == DatasetKind.SQL) {
            SqlFingerprint sql = SqlFingerprint.of(saved.sqlText());
            details.put("sqlLength", sql.length());
            details.put("datasetSqlSha256", sql.sha256());
        } else {
            details.put("schema", saved.sourceSchema());
            details.put("table", saved.sourceTable());
        }
        return event(AuditAction.DATASET_CREATED, saved, details);
    }

    /** @param fieldsAfter the same fields as {@code fieldsBefore} in the same order, with their new settings */
    static AuditEvent updated(Dataset before, Dataset after, List<DatasetField> fieldsBefore,
            List<DatasetField> fieldsAfter) {
        int changedFieldCount = 0;
        for (int i = 0; i < fieldsBefore.size(); i++) {
            if (!fieldsBefore.get(i).equals(fieldsAfter.get(i))) {
                changedFieldCount++;
            }
        }
        List<String> changedFields = new ArrayList<>();
        if (!before.name().equals(after.name())) {
            changedFields.add("name");
        }
        if (!Objects.equals(before.description(), after.description())) {
            changedFields.add("description");
        }
        if (changedFieldCount > 0) {
            changedFields.add("fields");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("changedFields", changedFields);
        details.put("changedFieldCount", changedFieldCount);
        return event(AuditAction.DATASET_UPDATED, after, details);
    }

    static AuditEvent sqlUpdated(Dataset before, Dataset after, int fieldsAdded, int fieldsRemoved) {
        SqlFingerprint from = SqlFingerprint.of(before.sqlText());
        SqlFingerprint to = SqlFingerprint.of(after.sqlText());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sqlLengthFrom", from.length());
        details.put("sqlLengthTo", to.length());
        details.put("datasetSqlSha256From", from.sha256());
        details.put("datasetSqlSha256To", to.sha256());
        details.put("fieldsAdded", fieldsAdded);
        details.put("fieldsRemoved", fieldsRemoved);
        return event(AuditAction.DATASET_SQL_UPDATED, after, details);
    }

    static AuditEvent deleted(Dataset last) {
        return event(AuditAction.DATASET_DELETED, last, kindAndDatasource(last));
    }

    private static Map<String, Object> kindAndDatasource(Dataset dataset) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", dataset.kind().name());
        details.put("datasourceId", dataset.datasourceId());
        return details;
    }

    private static AuditEvent event(AuditAction action, Dataset target, Map<String, Object> details) {
        return AuditEvent.of(action, AuditTargetType.DATASET, target.id(), target.name(), details);
    }
}

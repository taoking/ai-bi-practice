package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.junit.jupiter.api.Test;

/** Every field a save can change (openapi {@code AuditLog.details}); the rows themselves are in {@code DatasourceAuditIT}. */
class DatasourceAuditTest {

    private static final Datasource BEFORE = datasource("orders", "db1", 5432, "shop", "reader", "v1:old", "UTC", "old text");

    @Test
    void everyChangedFieldIsListedAndOnlyConnectionSettingsAndTimezoneCarryValues() {
        Datasource after = datasource("orders 2", "db2", 5433, "shop2", "reader2", "v1:new", "Asia/Tokyo", "new text");

        AuditEvent event = DatasourceAudit.updated(BEFORE, after, true);

        assertThat(event.action()).isEqualTo(AuditAction.DATASOURCE_UPDATED);
        assertThat(event.targetType()).isEqualTo(AuditTargetType.DATASOURCE);
        assertThat(event.targetId()).isEqualTo(11);
        assertThat(event.targetName()).isEqualTo("orders 2");
        assertThat(event.details()).isEqualTo(Map.of(
                "changedFields", List.of("name", "description", "host", "port", "database", "username", "password", "timezone"),
                "changes", Map.of(
                        "host", Map.of("from", "db1", "to", "db2"),
                        "port", Map.of("from", 5432, "to", 5433),
                        "database", Map.of("from", "shop", "to", "shop2"),
                        "username", Map.of("from", "reader", "to", "reader2"),
                        "timezone", Map.of("from", "UTC", "to", "Asia/Tokyo"))));
    }

    /** The ciphertext differs on every encryption, so only the request tells whether a password was entered. */
    @Test
    void ciphertextAloneIsNoChange() {
        Datasource after = datasource("orders", "db1", 5432, "shop", "reader", "v1:new", "UTC", "old text");

        assertThat(DatasourceAudit.updated(BEFORE, after, false).details()).isEqualTo(Map.of("changedFields", List.of()));
        assertThat(DatasourceAudit.updated(BEFORE, after, true).details())
                .isEqualTo(Map.of("changedFields", List.of("password")));
    }

    @Test
    void clearedDescriptionIsAChange() {
        Datasource after = datasource("orders", "db1", 5432, "shop", "reader", "v1:old", "UTC", null);

        assertThat(DatasourceAudit.updated(BEFORE, after, false).details())
                .isEqualTo(Map.of("changedFields", List.of("description")));
        assertThat(DatasourceAudit.updated(after, BEFORE, false).details())
                .isEqualTo(Map.of("changedFields", List.of("description")));
    }

    private static Datasource datasource(String name, String host, int port, String database, String username,
            String ciphertext, String timezone, String description) {
        return new Datasource(11L, name, DatabaseKind.POSTGRESQL, host, port, database, username, ciphertext, timezone,
                description, "PostgreSQL 18.7", PrivilegeLevel.READ_ONLY, PrivilegeFindings.NONE, Instant.EPOCH, null,
                null, null, DatasourceAccessMode.ALL_EDITORS, 1, 0L, Instant.EPOCH, Instant.EPOCH);
    }
}

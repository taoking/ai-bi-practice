package org.aibi.datasource;

import java.time.Instant;
import java.time.ZoneId;

import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.datasource.connect.StoredTarget;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The datasource aggregate, table {@code datasource} (数据模型 §3.2). Spring Data JDBC maps the components to the
 * snake_case columns.
 *
 * @param type               cannot change after creation (US-10)
 * @param passwordCiphertext {@code v1:...} (架构 §2.9); never leaves the module, never logged
 * @param privilegeLevel     result of the last read-only check; never {@code SUPERUSER} (refused before saving)
 * @param writeRiskAckBy     who acknowledged a WRITABLE / UNKNOWN account; {@code null} for READ_ONLY, or after that
 *                           user was deleted ({@code ON DELETE SET NULL}); the name is a snapshot (US-12)
 * @param accessMode         who may use it (PRD US-95); changed only by saving its grants, so every other write puts
 *                           back the value it read
 * @param ownerId            the creator, never changes (PRD US-07)
 * @param version            {@code null} for a new datasource; Spring Data JDBC inserts 0 (ADR-005 rule 5)
 */
@Table("datasource")
record Datasource(
        @Id Long id,
        String name,
        DatabaseKind type,
        String host,
        int port,
        String databaseName,
        String username,
        String passwordCiphertext,
        String timezone,
        String description,
        String serverVersion,
        PrivilegeLevel privilegeLevel,
        PrivilegeFindings privilegeFindings,
        Instant privilegeCheckedAt,
        Long writeRiskAckBy,
        String writeRiskAckByName,
        Instant writeRiskAckAt,
        DatasourceAccessMode accessMode,
        long ownerId,
        @Version Long version,
        Instant createdAt,
        Instant updatedAt) {

    ConnectionIdentity identity() {
        return new ConnectionIdentity(host, port, databaseName, username);
    }

    StoredTarget target() {
        return new StoredTarget(id, type, identity(), passwordCiphertext, ZoneId.of(timezone));
    }

    /** The fields an administrator edits (PUT replaces them all); the version is the request's (ADR-005 rule 5). */
    Datasource withSettings(String newName, String newHost, int newPort, String newDatabase, String newUsername,
            String newCiphertext, String newTimezone, String newDescription, long requestVersion, Instant now) {
        return new Datasource(id, newName, type, newHost, newPort, newDatabase, newUsername, newCiphertext, newTimezone,
                newDescription, serverVersion, privilegeLevel, privilegeFindings, privilegeCheckedAt, writeRiskAckBy,
                writeRiskAckByName, writeRiskAckAt, accessMode, ownerId, requestVersion, createdAt, now);
    }

    /** Result of a new read-only check; an earlier acknowledgement is never kept (US-12). */
    Datasource withCheck(String newServerVersion, PrivilegeLevel level, PrivilegeFindings findings, Instant checkedAt,
            Long ackBy, String ackByName, Instant ackAt) {
        return new Datasource(id, name, type, host, port, databaseName, username, passwordCiphertext, timezone,
                description, newServerVersion, level, findings, checkedAt, ackBy, ackByName, ackAt, accessMode, ownerId,
                version, createdAt, updatedAt);
    }

    @Override
    public String toString() {
        // Keeps the ciphertext out of logs and exception messages.
        return "Datasource[id=" + id + ", name=" + name + ", type=" + type + ", host=" + host + ", port=" + port
                + ", database=" + databaseName + ", username=" + username + ", passwordCiphertext=***, version="
                + version + "]";
    }
}

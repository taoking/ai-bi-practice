package org.aibi.datasource;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.privilege.PrivilegeFinding;
import org.aibi.datasource.privilege.PrivilegeLevel;

/**
 * openapi {@code Datasource}: never the password or its ciphertext, only {@code passwordSet: true} (US-10).
 * {@code description}, {@code serverVersion} and {@code writeRiskAcknowledgement} are sent as {@code null} when
 * empty, as the contract types them {@code [..., 'null']}.
 */
record DatasourceResponse(
        long id,
        String name,
        DatabaseKind type,
        String host,
        int port,
        String database,
        String username,
        boolean passwordSet,
        String timezone,
        String description,
        String serverVersion,
        Privilege privilege,
        WriteRiskAcknowledgement writeRiskAcknowledgement,
        Sync sync,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    record Privilege(PrivilegeLevel level, List<PrivilegeFinding> findings, Instant checkedAt) {
    }

    /** @param userId {@code null} once the acknowledging user was deleted; the name is a snapshot */
    record WriteRiskAcknowledgement(Long userId, String userName, Instant acknowledgedAt) {
    }

    /** openapi {@code DatasourceSync}: always {@code NEVER} until metadata sync arrives (US-16, Sprint 3). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Sync(String status, boolean truncated) {

        static final Sync NEVER = new Sync("NEVER", false);
    }

    static DatasourceResponse from(Datasource d, String ownerName) {
        WriteRiskAcknowledgement ack = d.writeRiskAckAt() == null
                ? null
                : new WriteRiskAcknowledgement(d.writeRiskAckBy(), d.writeRiskAckByName(), d.writeRiskAckAt());
        return new DatasourceResponse(d.id(), d.name(), d.type(), d.host(), d.port(), d.databaseName(), d.username(),
                true, d.timezone(), d.description(), d.serverVersion(),
                new Privilege(d.privilegeLevel(), d.privilegeFindings().items(), d.privilegeCheckedAt()), ack,
                Sync.NEVER, d.ownerId(), ownerName == null ? "" : ownerName, d.version(), d.createdAt(), d.updatedAt());
    }
}

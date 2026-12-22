package org.aibi.audit;

import java.time.Instant;
import java.time.ZoneOffset;

import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.persistence.JsonbConverters;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.support.GenericConversionService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** All {@code audit_log} statements (数据模型 §3.13). Rows are never updated. */
@Repository
class AuditQueries {

    private final JdbcClient jdbc;
    /** JdbcClient does not apply the converters registered for Spring Data JDBC. */
    private final GenericConversionService jsonb = new GenericConversionService();

    AuditQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
        JsonbConverters.all().forEach(jsonb::addConverter);
    }

    /** Takes the actor, IP and request ID from {@code origin}, not from {@code event.origin()}. */
    void insert(AuditEvent event, AuditOrigin origin, Instant occurredAt) {
        jdbc.sql("""
                INSERT INTO audit_log (occurred_at, action, actor_type, actor_id, actor_username, actor_role,
                                       target_type, target_id, target_name, client_ip, request_id, details)
                VALUES (:occurredAt, :action, :actorType, :actorId, :actorUsername, :actorRole,
                        :targetType, :targetId, :targetName, :clientIp, :requestId, :details)""")
                .param("occurredAt", occurredAt.atOffset(ZoneOffset.UTC))
                .param("action", event.action().name())
                .param("actorType", origin.actorType().name())
                .param("actorId", origin.actorId())
                .param("actorUsername", origin.actorUsername())
                .param("actorRole", name(origin.actorRole()))
                .param("targetType", name(event.targetType()))
                .param("targetId", event.targetId())
                .param("targetName", event.targetName())
                .param("clientIp", origin.clientIp())
                .param("requestId", origin.requestId())
                .param("details", jsonb.convert(new AuditDetails(event.details()), PGobject.class))
                .update();
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }
}

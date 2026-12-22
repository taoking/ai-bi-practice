package org.aibi.audit;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.aibi.common.audit.AuditActorType;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.persistence.JsonbConverters;
import org.aibi.common.persistence.Paging;
import org.aibi.common.security.Role;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.support.GenericConversionService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** All {@code audit_log} statements (数据模型 §3.13). Rows are never updated. */
@Repository
class AuditQueries {

    private static final String COLUMNS = "id, occurred_at, action, actor_type, actor_id, actor_username, actor_role, "
            + "target_type, target_id, target_name, client_ip, request_id, details";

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
                .param("occurredAt", timestamp(occurredAt))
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

    /** PRD §2.6, US-93; {@code q} matches the actor's username or the target's name. */
    PageResult<AuditLogResponse> list(PageQuery query, AuditLogFilter filter) {
        Paging paging = Paging.from("audit_log", COLUMNS);
        if (filter.action() != null) {
            paging.where("action = ?", filter.action().name());
        }
        if (filter.targetType() != null) {
            paging.where("target_type = ?", filter.targetType().name());
        }
        if (filter.targetId() != null) {
            paging.where("target_id = ?", filter.targetId());
        }
        if (filter.from() != null) {
            paging.where("occurred_at >= ?", timestamp(filter.from()));
        }
        if (filter.to() != null) {
            paging.where("occurred_at < ?", timestamp(filter.to()));
        }
        return paging.search(query.q(), "actor_username", "target_name").build(query).fetch(jdbc, this::row);
    }

    long countBefore(Instant cutoff) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE occurred_at < ?")
                .param(timestamp(cutoff)).query(Long.class).single();
    }

    /**
     * Deletes the oldest rows before {@code cutoff}, at most {@code limit}, and returns how many. One statement, so
     * without a surrounding transaction every batch commits on its own.
     */
    int deleteBatchBefore(Instant cutoff, int limit) {
        return jdbc.sql("""
                DELETE FROM audit_log
                 WHERE id IN (SELECT id FROM audit_log WHERE occurred_at < ? ORDER BY occurred_at LIMIT ?)""")
                .params(timestamp(cutoff), limit).update();
    }

    private AuditLogResponse row(ResultSet rs, int rowNum) throws SQLException {
        String role = rs.getString("actor_role");
        AuditLogResponse.Actor actor = new AuditLogResponse.Actor(AuditActorType.valueOf(rs.getString("actor_type")),
                rs.getObject("actor_id", Long.class), rs.getString("actor_username"),
                role == null ? null : Role.valueOf(role));
        // Type, ID and name are all set or all null (ck_audit_log_target).
        String targetType = rs.getString("target_type");
        AuditLogResponse.Target target = targetType == null ? null
                : new AuditLogResponse.Target(targetType, rs.getLong("target_id"), rs.getString("target_name"));
        return new AuditLogResponse(rs.getLong("id"), rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getString("action"), actor, target, rs.getString("client_ip"), rs.getString("request_id"),
                jsonb.convert(rs.getObject("details"), AuditDetails.class).values());
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }
}

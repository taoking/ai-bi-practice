package org.aibi.common.audit;

import java.util.Objects;

import org.aibi.common.security.Role;

/**
 * Who triggered an action and from where (架构 §2.13.1). Immutable, so it can be handed to a background thread.
 *
 * @param actorId       set exactly when {@code actorType} is {@code USER}
 * @param actorUsername the name at that time; {@code null} for other actor types, or when the user was just deleted
 * @param actorRole     the role at that time; set exactly when {@code actorType} is {@code USER}
 * @param clientIp      {@code null} outside a request
 * @param requestId     {@code null} outside a request
 */
public record AuditOrigin(AuditActorType actorType, Long actorId, String actorUsername, Role actorRole,
        String clientIp, String requestId) {

    public AuditOrigin {
        Objects.requireNonNull(actorType, "actorType");
        if (actorType == AuditActorType.USER) {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(actorRole, "actorRole");
        } else if (actorId != null || actorUsername != null || actorRole != null) {
            throw new IllegalArgumentException("only a USER actor has an ID, a username and a role");
        }
    }

    public static AuditOrigin user(long id, String username, Role role, String clientIp, String requestId) {
        return new AuditOrigin(AuditActorType.USER, id, username, role, clientIp, requestId);
    }

    public static AuditOrigin system(String clientIp, String requestId) {
        return new AuditOrigin(AuditActorType.SYSTEM, null, null, null, clientIp, requestId);
    }

    /** Only for {@link AuditAction#LOGIN_FAILED}. */
    public static AuditOrigin anonymous(String clientIp, String requestId) {
        return new AuditOrigin(AuditActorType.ANONYMOUS, null, null, null, clientIp, requestId);
    }
}

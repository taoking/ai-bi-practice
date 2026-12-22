package org.aibi.common.audit;

/** Who did it, same values as {@code AuditActorType} in openapi.yaml. */
public enum AuditActorType {
    /** A signed-in user. */
    USER,
    /** Nobody signed in: first administrator at startup, purge, a sync triggered without a user. */
    SYSTEM,
    /** An unauthenticated request; only for {@link AuditAction#LOGIN_FAILED}. */
    ANONYMOUS
}

package org.aibi.datasource.privilege;

/**
 * Result of the read-only check (US-12, ADR-006 §1), same values as {@code PrivilegeLevel} in openapi.yaml.
 * Declared from least to most severe as far as saving goes: {@code UNKNOWN} is handled like
 * {@code WRITABLE} (fail-closed), {@code SUPERUSER} is refused.
 */
public enum PrivilegeLevel {
    READ_ONLY,
    WRITABLE,
    UNKNOWN,
    SUPERUSER;

    /** The more severe of the two. */
    PrivilegeLevel max(PrivilegeLevel other) {
        return other.ordinal() > ordinal() ? other : this;
    }
}

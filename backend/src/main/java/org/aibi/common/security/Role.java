package org.aibi.common.security;

/** The three roles of PRD §1, same values as {@code Role} in openapi.yaml. */
public enum Role {
    ADMIN, EDITOR, VIEWER;

    /** The Spring Security authority, e.g. {@code ROLE_ADMIN}, matched by {@code hasRole('ADMIN')}. */
    public String authority() {
        return "ROLE_" + name();
    }
}

package org.aibi.datasource.privilege;

/**
 * One finding of the read-only check (openapi {@code PrivilegeFinding}). The frontend shows only
 * {@code message}.
 */
public record PrivilegeFinding(Code code, String message) {

    /** Finding categories of openapi {@code PrivilegeFinding.code}; the MySQL ones arrive with US-15. */
    public enum Code {
        ROLE_ATTRIBUTE,
        PREDEFINED_ROLE,
        FUNCTION_EXECUTE,
        DATABASE_CREATE,
        SCHEMA_CREATE,
        TABLE_WRITE,
        COLUMN_WRITE,
        SEQUENCE_UPDATE,
        CHECK_FAILED,
        VERSION_UNSUPPORTED
    }
}

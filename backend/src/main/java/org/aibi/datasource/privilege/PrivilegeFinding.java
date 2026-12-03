package org.aibi.datasource.privilege;

/**
 * One finding of the read-only check (openapi {@code PrivilegeFinding}). The frontend shows only
 * {@code message}.
 */
public record PrivilegeFinding(Code code, String message) {

    /** Finding categories of openapi {@code PrivilegeFinding.code}. */
    public enum Code {
        // PostgreSQL
        ROLE_ATTRIBUTE,
        PREDEFINED_ROLE,
        FUNCTION_EXECUTE,
        DATABASE_CREATE,
        SCHEMA_CREATE,
        TABLE_WRITE,
        COLUMN_WRITE,
        SEQUENCE_UPDATE,
        // MySQL (US-15): privileges on *.*, on db.*, on a table / column / routine
        GLOBAL_PRIVILEGE,
        DATABASE_PRIVILEGE,
        TABLE_PRIVILEGE,
        ROLE_EXPANSION_FAILED,
        GRANT_UNPARSEABLE,
        // both
        CHECK_FAILED,
        VERSION_UNSUPPORTED
    }
}

package org.aibi.datasource.api;

/**
 * Who may use a datasource besides ADMINs (PRD US-95), same values as {@code DatasourceAccessMode} in openapi.yaml and
 * {@code ck_datasource_access_mode}. Stored and shown, but not enforced yet (CR-007, #485 to #489).
 */
public enum DatasourceAccessMode {
    /** Every EDITOR; the grants are kept but have no effect. */
    ALL_EDITORS,
    /** Only the EDITORs with a row in {@code datasource_grant}. */
    GRANTED
}

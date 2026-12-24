package org.aibi.datasource.api;

/**
 * Who may use a datasource besides ADMINs (PRD US-95), same values as {@code DatasourceAccessMode} in openapi.yaml and
 * {@code ck_datasource_access_mode}. Ask {@link DatasourceAccess} whether somebody may use one.
 */
public enum DatasourceAccessMode {
    /** Every EDITOR; the grants are kept but have no effect. */
    ALL_EDITORS,
    /** Only the EDITORs with a row in {@code datasource_grant}. */
    GRANTED
}

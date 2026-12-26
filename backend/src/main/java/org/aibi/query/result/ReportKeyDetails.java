package org.aibi.query.result;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of 422 {@code REPORT_DATA_INVALID} when the groups of two sources cannot be matched, as this module
 * knows them (openapi.yaml {@code ReportDataInvalidDetails}); the {@code report} module turns {@code sourceKey} into
 * {@code sourceId}. Never holds a value of a group.
 *
 * @param reason    {@link #KEY_COLLATION_MISMATCH} or {@link #KEY_AMBIGUOUS}
 * @param cellId    {@code key} of the {@code ReportQuery.Group}
 * @param sourceKey the source in question; {@code null} for the owner of the group when it is not known here
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportKeyDetails(String reason, String cellId, String sourceKey) {

    /** The database compares the fields by different rules. */
    public static final String KEY_COLLATION_MISMATCH = "KEY_COLLATION_MISMATCH";
    /** Two groups of one source show the same value. */
    public static final String KEY_AMBIGUOUS = "KEY_AMBIGUOUS";

    public ReportKeyDetails {
        if (!KEY_COLLATION_MISMATCH.equals(reason) && !KEY_AMBIGUOUS.equals(reason)) {
            throw new IllegalArgumentException("unknown reason " + reason);
        }
        Objects.requireNonNull(cellId, "cellId");
    }
}

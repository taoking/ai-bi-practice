package org.aibi.dataset;

import java.util.List;
import java.util.Objects;

import org.aibi.common.reference.ResourceRef;

/**
 * {@code details} of 422 {@code DATASET_FIELD_IN_USE} (openapi.yaml {@code DatasetFieldInUseDetails}, PRD US-33):
 * the disappearing fields that are still referenced, up to 50 referring charts / dashboards, and the total count.
 */
public record DatasetFieldInUseDetails(List<FieldRef> fields, List<ResourceRef> references, long total) {

    public DatasetFieldInUseDetails {
        fields = List.copyOf(fields);
        references = List.copyOf(references);
        if (total < 0) {
            throw new IllegalArgumentException("total must not be negative: " + total);
        }
    }

    /** One disappearing field that is still referenced. */
    public record FieldRef(long fieldId, String columnName) {

        public FieldRef {
            Objects.requireNonNull(columnName, "columnName");
        }
    }
}

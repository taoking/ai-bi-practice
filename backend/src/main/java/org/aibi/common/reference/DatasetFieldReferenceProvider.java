package org.aibi.common.reference;

import java.util.List;

/** A provider of dataset field references from one {@link ResourceType}. */
public interface DatasetFieldReferenceProvider extends ReferenceProvider {

    @Override
    default ReferencedType referencedType() {
        return ReferencedType.DATASET_FIELD;
    }

    /** Counts the distinct resources that reference any of the given field IDs. The list must be non-empty. */
    long countDistinctReferrers(List<Long> fieldIds);
}

package org.aibi.common.reference;

import org.aibi.common.security.CurrentUser;

/**
 * Implemented by a referring module: "which of my resources reference this one?" (架构 §2.3, ADR-005 rule 10,
 * 按人可见范围设计 §6.4). The referenced module asks through {@link ReferenceRegistry}, so it never depends on the
 * referrer. Providers of dataset field references implement {@link DatasetFieldReferenceProvider} for multi-field counts.
 */
public interface ReferenceProvider {

    /** What this provider's resources reference, e.g. {@link ReferencedType#USER} through {@code owner_id}. */
    ReferencedType referencedType();

    /**
     * The first {@code limit} referrers by ID ascending, and the total. Providers decide {@code accessible} and any
     * name masking for {@code viewer}.
     */
    References find(long referencedId, int limit, CurrentUser viewer);
}

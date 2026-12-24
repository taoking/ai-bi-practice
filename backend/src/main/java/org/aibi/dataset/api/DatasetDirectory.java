package org.aibi.dataset.api;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.aibi.common.security.CurrentUser;

/**
 * Looks up saved datasets for other modules (架构 §2.2). Implemented in the dataset module.
 *
 * <p>Also answers who may use a dataset (PRD US-95, 架构 §2.14.2) for {@code chart} and {@code dashboard}, which may not
 * depend on {@code datasource}: whoever may use its datasource. Looked up on every call, never cached.
 */
public interface DatasetDirectory {

    /**
     * Names of datasets, one query for all IDs (ADR-005 rule 10: list and detail pages show {@code datasetName}).
     *
     * @return by ID; IDs without a dataset are missing
     */
    Map<Long, String> findNames(Collection<Long> datasetIds);

    /**
     * @throws org.aibi.common.error.ApiException 404 {@code DATASET} when it does not exist, 403
     *         {@code DATASOURCE_NOT_GRANTED} when the user may not use its datasource (logged as
     *         {@code datasource.access_denied})
     */
    void requireUsable(CurrentUser user, long datasetId);

    /**
     * Which of these datasets the user may use; one query for all of them. Refuses nothing and logs nothing.
     *
     * @return the usable ones; missing datasets are left out
     */
    Set<Long> findUsable(CurrentUser user, Collection<Long> datasetIds);

    /** All datasets on a datasource, for lists filtered by it; empty when it has none or does not exist. */
    Set<Long> findIdsByDatasource(long datasourceId);
}

package org.aibi.datasource.api;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/** Looks up saved datasources for other modules (架构 §2.2). Implemented in the datasource module. */
public interface DatasourceCatalog {

    /** Empty when no datasource has this ID. */
    Optional<DatasourceHandle> find(long datasourceId);

    /**
     * Names and types of datasources, one query for all IDs (ADR-005 rule 10: list pages show {@code datasourceName}).
     *
     * @return by ID; IDs without a datasource are missing
     */
    Map<Long, DatasourceSummary> findSummaries(Collection<Long> datasourceIds);
}

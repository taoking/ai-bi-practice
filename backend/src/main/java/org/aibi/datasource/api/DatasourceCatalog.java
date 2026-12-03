package org.aibi.datasource.api;

import java.util.Optional;

/** Looks up saved datasources for other modules (架构 §2.2). Implemented in the datasource module. */
public interface DatasourceCatalog {

    /** Empty when no datasource has this ID. */
    Optional<DatasourceHandle> find(long datasourceId);
}

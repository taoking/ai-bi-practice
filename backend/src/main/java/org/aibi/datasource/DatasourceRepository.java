package org.aibi.datasource;

import org.springframework.data.repository.ListCrudRepository;

/** Spring Data JDBC repository of the datasource aggregate (ADR-005). */
interface DatasourceRepository extends ListCrudRepository<Datasource, Long> {
}

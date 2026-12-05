package org.aibi.dataset;

import org.springframework.data.repository.ListCrudRepository;

/** Spring Data JDBC repository of the dataset root only; fields go through {@link DatasetFieldWriter} (ADR-005). */
interface DatasetRepository extends ListCrudRepository<Dataset, Long> {
}

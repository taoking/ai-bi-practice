package org.aibi.chart;

import org.springframework.data.repository.CrudRepository;

/** Aggregate root repository for {@code chart} (ADR-005 rule 3). */
interface ChartRepository extends CrudRepository<Chart, Long> {
}

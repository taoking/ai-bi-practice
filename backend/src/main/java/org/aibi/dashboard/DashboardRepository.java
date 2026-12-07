package org.aibi.dashboard;

import org.springframework.data.repository.CrudRepository;

/** Aggregate repository of {@link Dashboard} (ADR-005 rule 2). */
interface DashboardRepository extends CrudRepository<Dashboard, Long> {
}

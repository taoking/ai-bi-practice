package org.aibi.report;

import org.springframework.data.repository.CrudRepository;

/** Aggregate root repository for {@code report} (ADR-005 rule 3); the derived tables: {@link ReportUsageWriter}. */
interface ReportRepository extends CrudRepository<Report, Long> {
}

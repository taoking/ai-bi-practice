package org.aibi.report;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.TemplateUsage;
import org.aibi.report.template.TemplateUsage.FieldRef;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Rewrites the derived tables {@code report_dataset} and {@code report_field_usage} from {@link TemplateUsage} in the
 * transaction that writes the {@code report} root (数据模型 §1.1, §3.15). Call it <em>after</em> writing the root, whose
 * row lock orders concurrent writers. Rows are inserted in ascending order, so two writers lock datasets the same way
 * round.
 */
@Repository
class ReportUsageWriter {

    private static final int BATCH_SIZE = 1000;

    private final JdbcTemplate jdbc;

    ReportUsageWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void replace(long reportId, ReportTemplate template) {
        Collection<Long> datasetIds = TemplateUsage.datasetIds(template);
        jdbc.update("DELETE FROM report_dataset WHERE report_id = ?", reportId);
        jdbc.batchUpdate("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)", datasetIds, BATCH_SIZE,
                (statement, datasetId) -> {
                    statement.setLong(1, reportId);
                    statement.setLong(2, datasetId);
                });
        List<FieldRef> fields = TemplateUsage.fields(template).stream()
                .sorted(Comparator.comparingLong(FieldRef::datasetId).thenComparingLong(FieldRef::fieldId))
                .toList();
        jdbc.update("DELETE FROM report_field_usage WHERE report_id = ?", reportId);
        jdbc.batchUpdate("INSERT INTO report_field_usage (report_id, dataset_id, field_id) VALUES (?, ?, ?)", fields,
                BATCH_SIZE, (statement, field) -> {
                    statement.setLong(1, reportId);
                    statement.setLong(2, field.datasetId());
                    statement.setLong(3, field.fieldId());
                });
    }
}

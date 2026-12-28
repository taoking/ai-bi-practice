package org.aibi.report.references;

import java.util.List;
import java.util.Map;

import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.security.CurrentUser;
import org.aibi.report.ReportAccess;
import org.aibi.report.ReportVisibility;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reports with a source on a dataset block deleting that dataset (PRD US-30, US-72, 数据模型 §6:
 * {@code report_dataset.dataset_id}). Invisible reports are masked via {@link ReportAccess#toResourceRef}.
 */
@Component
class DatasetRefsFromReports implements ReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    DatasetRefsFromReports(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public ReferencedType referencedType() {
        return ReferencedType.DATASET;
    }

    @Override
    public References find(long datasetId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("SELECT report.id, report.name, report.visibility, report.owner_id, "
                + ReportAccess.ON_LIST + " AS on_list " + """
                  FROM report_dataset d
                  JOIN report ON report.id = d.report_id
                 WHERE d.dataset_id = ?
                 ORDER BY report.id ASC
                 LIMIT ?""")
                .params(viewer.id(), datasetId, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("name"),
                        ReportVisibility.valueOf(rs.getString("visibility")), rs.getLong("owner_id"),
                        rs.getBoolean("on_list")))
                .list();
        if (rows.isEmpty()) {
            return References.NONE;
        }
        Map<Long, String> owners = users.findDisplayNames(rows.stream().map(Row::ownerId).distinct().toList());
        List<ResourceRef> refs = rows.stream()
                .map(r -> ReportAccess.toResourceRef(viewer, r.id(), r.name(), r.visibility(), r.ownerId(),
                        owners.getOrDefault(r.ownerId(), ""), r.onList()))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(*) FROM report_dataset WHERE dataset_id = ?")
                        .param(datasetId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, ReportVisibility visibility, long ownerId, boolean onList) {
    }
}

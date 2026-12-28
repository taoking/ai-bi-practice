package org.aibi.report.references;

import java.util.List;
import java.util.Map;

import org.aibi.common.reference.DatasetFieldReferenceProvider;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.security.CurrentUser;
import org.aibi.report.ReportAccess;
import org.aibi.report.ReportVisibility;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reports using a dataset field block removing that field when updating a SQL dataset (PRD US-33, US-72, 数据模型 §6:
 * {@code report_field_usage.field_id}). Invisible reports are masked via {@link ReportAccess#toResourceRef}.
 */
@Component
class FieldRefsFromReports implements DatasetFieldReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    FieldRefsFromReports(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public long countDistinctReferrers(List<Long> fieldIds) {
        return jdbc.sql("SELECT count(DISTINCT report_id) FROM report_field_usage WHERE field_id IN (:fieldIds)")
                .param("fieldIds", fieldIds).query(Long.class).single();
    }

    @Override
    public References find(long fieldId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("SELECT report.id, report.name, report.visibility, report.owner_id, "
                + ReportAccess.ON_LIST + " AS on_list " + """
                  FROM report_field_usage u
                  JOIN report ON report.id = u.report_id
                 WHERE u.field_id = ?
                 ORDER BY report.id ASC
                 LIMIT ?""")
                .params(viewer.id(), fieldId, limit)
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
                : jdbc.sql("SELECT count(*) FROM report_field_usage WHERE field_id = ?")
                        .param(fieldId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, ReportVisibility visibility, long ownerId, boolean onList) {
    }
}

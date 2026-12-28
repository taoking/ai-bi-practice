package org.aibi.chart.references;

import java.util.List;
import java.util.Map;

import org.aibi.chart.ChartAccess;
import org.aibi.common.reference.DatasetFieldReferenceProvider;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Charts using a dataset field block removing that field when updating a SQL dataset (PRD US-33, US-72, 数据模型 §6:
 * {@code chart_field_usage.field_id}). Invisible charts are masked via {@link ChartAccess#toResourceRef}.
 */
@Component
class FieldRefsFromCharts implements DatasetFieldReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    FieldRefsFromCharts(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public long countDistinctReferrers(List<Long> fieldIds) {
        return jdbc.sql("SELECT count(DISTINCT chart_id) FROM chart_field_usage WHERE field_id IN (:fieldIds)")
                .param("fieldIds", fieldIds).query(Long.class).single();
    }

    @Override
    public References find(long fieldId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("SELECT chart.id, chart.name, chart.visibility, chart.owner_id, "
                        + ChartAccess.ON_LIST + " AS on_list " + """
                  FROM chart_field_usage u
                  JOIN chart ON chart.id = u.chart_id
                 WHERE u.field_id = ?
                 ORDER BY chart.id ASC
                 LIMIT ?""")
                .params(viewer.id(), fieldId, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("name"),
                        ResourceVisibility.valueOf(rs.getString("visibility")), rs.getLong("owner_id"),
                        rs.getBoolean("on_list")))
                .list();
        if (rows.isEmpty()) {
            return References.NONE;
        }
        Map<Long, String> owners = users.findDisplayNames(rows.stream().map(Row::ownerId).distinct().toList());
        List<ResourceRef> refs = rows.stream()
                .map(r -> ChartAccess.toResourceRef(viewer, r.id(), r.name(), r.visibility(), r.ownerId(),
                        owners.getOrDefault(r.ownerId(), ""), r.onList()))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(*) FROM chart_field_usage WHERE field_id = ?")
                        .param(fieldId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, ResourceVisibility visibility, long ownerId, boolean onList) {
    }
}

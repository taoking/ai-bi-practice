package org.aibi.dashboard.references;

import java.util.List;
import java.util.Map;

import org.aibi.common.reference.DatasetFieldReferenceProvider;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.dashboard.DashboardAccess;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Dashboards whose global filters bind to a dataset field block removing that field when updating a SQL dataset
 * (PRD US-33, US-72, 数据模型 §6: {@code dashboard_filter_usage.field_id}). Distinct per dashboard because one dashboard
 * may bind more than one filter to the same field. Invisible dashboards are masked via
 * {@link DashboardAccess#toResourceRef}.
 */
@Component
class FieldRefsFromDashboards implements DatasetFieldReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    FieldRefsFromDashboards(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public long countDistinctReferrers(List<Long> fieldIds) {
        return jdbc.sql("SELECT count(DISTINCT dashboard_id) FROM dashboard_filter_usage WHERE field_id IN (:fieldIds)")
                .param("fieldIds", fieldIds).query(Long.class).single();
    }

    @Override
    public References find(long fieldId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("SELECT DISTINCT dashboard.id, dashboard.name, dashboard.visibility, "
                        + "dashboard.owner_id, " + DashboardAccess.ON_LIST + " AS on_list " + """
                  FROM dashboard_filter_usage u
                  JOIN dashboard ON dashboard.id = u.dashboard_id
                 WHERE u.field_id = ?
                 ORDER BY dashboard.id ASC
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
                .map(r -> DashboardAccess.toResourceRef(viewer, r.id(), r.name(), r.visibility(), r.ownerId(),
                        owners.getOrDefault(r.ownerId(), ""), r.onList()))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(DISTINCT dashboard_id) FROM dashboard_filter_usage WHERE field_id = ?")
                        .param(fieldId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, ResourceVisibility visibility, long ownerId, boolean onList) {
    }
}

package org.aibi.dashboard.references;

import java.util.List;
import java.util.Map;

import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.dashboard.DashboardAccess;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Dashboards placing a chart in their layout block deleting that chart (PRD US-51, US-72, 数据模型 §6). Invisible
 * dashboards are masked via {@link DashboardAccess#toResourceRef}.
 */
@Component
class ChartRefsFromDashboards implements ReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    ChartRefsFromDashboards(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public ReferencedType referencedType() {
        return ReferencedType.CHART;
    }

    @Override
    public References find(long chartId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("SELECT dashboard.id, dashboard.name, dashboard.visibility, dashboard.owner_id, "
                        + DashboardAccess.ON_LIST + " AS on_list " + """
                  FROM dashboard_chart dc
                  JOIN dashboard ON dashboard.id = dc.dashboard_id
                 WHERE dc.chart_id = ?
                 ORDER BY dashboard.id ASC
                 LIMIT ?""")
                .params(viewer.id(), chartId, limit)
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
                : jdbc.sql("SELECT count(*) FROM dashboard_chart WHERE chart_id = ?")
                        .param(chartId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, ResourceVisibility visibility, long ownerId, boolean onList) {
    }
}

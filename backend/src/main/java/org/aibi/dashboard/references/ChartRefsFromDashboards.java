package org.aibi.dashboard.references;

import java.util.List;
import java.util.Map;

import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Dashboards placing a chart in their layout block deleting that chart (PRD US-51, US-72, 数据模型 §6). */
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
        List<Row> rows = jdbc.sql("""
                SELECT d.id, d.name, d.owner_id
                  FROM dashboard_chart dc
                  JOIN dashboard d ON d.id = dc.dashboard_id
                 WHERE dc.chart_id = ?
                 ORDER BY d.id ASC
                 LIMIT ?""")
                .params(chartId, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("name"), rs.getLong("owner_id")))
                .list();
        if (rows.isEmpty()) {
            return References.NONE;
        }
        Map<Long, String> owners = users.findDisplayNames(rows.stream().map(Row::ownerId).distinct().toList());
        List<ResourceRef> refs = rows.stream()
                .map(r -> new ResourceRef(ResourceType.DASHBOARD, r.id(), r.name(), r.ownerId(),
                        owners.getOrDefault(r.ownerId(), ""), true))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(*) FROM dashboard_chart WHERE chart_id = ?")
                        .param(chartId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, long ownerId) {
    }
}

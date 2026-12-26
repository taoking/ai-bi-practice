package org.aibi.dashboard.references;

import java.util.List;
import java.util.Map;

import org.aibi.common.reference.DatasetFieldReferenceProvider;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Dashboards whose global filters bind to a dataset field block removing that field when updating a SQL dataset
 * (PRD US-33, US-72, 数据模型 §6: {@code dashboard_filter_usage.field_id}). Distinct per dashboard because one dashboard
 * may bind more than one filter to the same field.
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
        List<Row> rows = jdbc.sql("""
                SELECT DISTINCT d.id, d.name, d.owner_id
                  FROM dashboard_filter_usage u
                  JOIN dashboard d ON d.id = u.dashboard_id
                 WHERE u.field_id = ?
                 ORDER BY d.id ASC
                 LIMIT ?""")
                .params(fieldId, limit)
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
                : jdbc.sql("SELECT count(DISTINCT dashboard_id) FROM dashboard_filter_usage WHERE field_id = ?")
                        .param(fieldId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, long ownerId) {
    }
}

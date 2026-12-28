package org.aibi.chart.references;

import java.util.List;

import org.aibi.chart.ChartAccess;
import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Charts owned by a user block deleting that user (PRD US-05, US-72, 数据模型 §6: {@code chart.owner_id}). Invisible
 * charts are masked via {@link ChartAccess#toResourceRef}, though only ADMINs delete users today and see all of them.
 */
@Component
class UserRefsFromCharts implements ReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    UserRefsFromCharts(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public ReferencedType referencedType() {
        return ReferencedType.USER;
    }

    @Override
    public References find(long userId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("SELECT id, name, visibility, " + ChartAccess.ON_LIST + " AS on_list " + """
                  FROM chart
                 WHERE owner_id = ?
                 ORDER BY id ASC
                 LIMIT ?""")
                .params(viewer.id(), userId, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("name"),
                        ResourceVisibility.valueOf(rs.getString("visibility")), rs.getBoolean("on_list")))
                .list();
        if (rows.isEmpty()) {
            return References.NONE;
        }
        String ownerName = users.findDisplayNames(List.of(userId)).getOrDefault(userId, "");
        List<ResourceRef> refs = rows.stream()
                .map(r -> ChartAccess.toResourceRef(viewer, r.id(), r.name(), r.visibility(), userId, ownerName,
                        r.onList()))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(*) FROM chart WHERE owner_id = ?")
                        .param(userId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, ResourceVisibility visibility, boolean onList) {
    }
}

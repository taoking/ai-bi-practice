package org.aibi.report.references;

import java.util.List;

import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.user.api.UserDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reports owned by a user block deleting that user (PRD US-05, US-72, 数据模型 §6: {@code report.owner_id}). */
@Component
class UserRefsFromReports implements ReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    UserRefsFromReports(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public ReferencedType referencedType() {
        return ReferencedType.USER;
    }

    @Override
    public References find(long userId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("""
                SELECT id, name
                  FROM report
                 WHERE owner_id = ?
                 ORDER BY id ASC
                 LIMIT ?""")
                .params(userId, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("name")))
                .list();
        if (rows.isEmpty()) {
            return References.NONE;
        }
        String ownerName = users.findDisplayNames(List.of(userId)).getOrDefault(userId, "");
        List<ResourceRef> refs = rows.stream()
                .map(r -> new ResourceRef(ResourceType.REPORT, r.id(), r.name(), userId, ownerName, true))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(*) FROM report WHERE owner_id = ?")
                        .param(userId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name) {
    }
}

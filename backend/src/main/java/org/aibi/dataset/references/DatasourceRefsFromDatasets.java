package org.aibi.dataset.references;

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

/** Datasets built on a datasource block deleting that datasource (PRD US-10, US-72, 数据模型 §6: {@code dataset.datasource_id}). */
@Component
class DatasourceRefsFromDatasets implements ReferenceProvider {

    private final JdbcClient jdbc;
    private final UserDirectory users;

    DatasourceRefsFromDatasets(JdbcClient jdbc, UserDirectory users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override
    public ReferencedType referencedType() {
        return ReferencedType.DATASOURCE;
    }

    @Override
    public References find(long datasourceId, int limit, CurrentUser viewer) {
        List<Row> rows = jdbc.sql("""
                SELECT id, name, owner_id
                  FROM dataset
                 WHERE datasource_id = ?
                 ORDER BY id ASC
                 LIMIT ?""")
                .params(datasourceId, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("name"), rs.getLong("owner_id")))
                .list();
        if (rows.isEmpty()) {
            return References.NONE;
        }
        Map<Long, String> owners = users.findDisplayNames(rows.stream().map(Row::ownerId).distinct().toList());
        List<ResourceRef> refs = rows.stream()
                .map(r -> new ResourceRef(ResourceType.DATASET, r.id(), r.name(), r.ownerId(),
                        owners.getOrDefault(r.ownerId(), ""), true))
                .toList();
        long total = rows.size() < limit ? rows.size()
                : jdbc.sql("SELECT count(*) FROM dataset WHERE datasource_id = ?")
                        .param(datasourceId).query(Long.class).single();
        return new References(refs, total);
    }

    private record Row(long id, String name, long ownerId) {
    }
}

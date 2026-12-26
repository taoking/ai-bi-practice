package org.aibi.datasource;

import java.util.List;

import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.user.api.UserDirectory;
import org.springframework.stereotype.Component;

/** Datasources owned by a user block deleting that user (PRD US-05, 数据模型 §6: {@code datasource.owner_id}). */
@Component
class DatasourceUserReferences implements ReferenceProvider {

    private final DatasourceQueries queries;
    private final UserDirectory users;

    DatasourceUserReferences(DatasourceQueries queries, UserDirectory users) {
        this.queries = queries;
        this.users = users;
    }

    @Override
    public ReferencedType referencedType() {
        return ReferencedType.USER;
    }

    @Override
    public References find(long userId, int limit, CurrentUser viewer) {
        List<DatasourceQueries.OwnedRow> rows = queries.findOwnedBy(userId, limit);
        if (rows.isEmpty()) {
            return References.NONE;
        }
        String ownerName = users.findDisplayNames(List.of(userId)).getOrDefault(userId, "");
        List<ResourceRef> refs = rows.stream()
                .map(r -> new ResourceRef(ResourceType.DATASOURCE, r.id(), r.name(), userId, ownerName, true))
                .toList();
        long total = rows.size() < limit ? rows.size() : queries.countOwnedBy(userId);
        return new References(refs, total);
    }
}

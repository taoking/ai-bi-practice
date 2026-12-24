package org.aibi.datasource.access;

import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.UsableDatasources;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@link DatasourceAccess} on {@code datasource.access_mode} and {@code datasource_grant} (架构 §2.14.1). */
@Component
class StoredDatasourceAccess implements DatasourceAccess {

    private static final Logger log = LoggerFactory.getLogger(StoredDatasourceAccess.class);

    private final DatasourceGrantQueries queries;

    StoredDatasourceAccess(DatasourceGrantQueries queries) {
        this.queries = queries;
    }

    @Override
    public boolean canUse(CurrentUser user, long datasourceId) {
        return switch (user.role()) {
            case ADMIN -> true;
            case EDITOR -> queries.isOpenOrGranted(datasourceId, user.id());
            case VIEWER -> false;
        };
    }

    @Override
    public void requireUsable(CurrentUser user, long datasourceId) {
        if (!canUse(user, datasourceId)) {
            // Who: the userId of the MDC. No names; "entry" is for the query module, which logs its own refusals.
            log.info("datasource.access_denied datasourceId={} entry=-", datasourceId);
            throw new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED);
        }
    }

    @Override
    public UsableDatasources usable(CurrentUser user) {
        return switch (user.role()) {
            case ADMIN -> new UsableDatasources.All();
            case EDITOR -> new UsableDatasources.Only(queries.findOpenOrGranted(user.id()));
            case VIEWER -> new UsableDatasources.Only(Set.of());
        };
    }
}

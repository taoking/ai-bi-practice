package org.aibi.audit;

import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.springframework.stereotype.Service;

/** Reads the audit log (PRD US-93). Reading it is not audited. */
@Service
class AuditLogService {

    private final AuditQueries queries;

    AuditLogService(AuditQueries queries) {
        this.queries = queries;
    }

    PageResult<AuditLogResponse> list(PageQuery query, AuditLogFilter filter) {
        return queries.list(query, filter);
    }
}

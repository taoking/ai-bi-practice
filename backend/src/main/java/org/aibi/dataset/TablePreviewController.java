package org.aibi.dataset;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.validation.CodePointLength;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.TablePreviewQuery;
import org.aibi.query.result.QueryResult;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * openapi {@code previewSourceTable} (PRD US-17): {@code x-roles: [ADMIN, EDITOR]}, {@code x-owner-check: false}. The
 * path is under {@code /api/datasources}, but the datasource module may not depend on query, so the endpoint lives
 * here (架构 §2.6.1).
 */
@RestController
class TablePreviewController {

    /** openapi {@code SchemaName} / {@code TableName}: 1..255 characters. */
    static final int MAX_NAME_LENGTH = 255;

    private final QueryService queries;

    TablePreviewController(QueryService queries) {
        this.queries = queries;
    }

    /** Missing names are BAD_REQUEST. Invalid lengths fail validation before the role check. */
    @EditorOrAdmin
    @GetMapping("/api/datasources/{id}/table-preview")
    QueryResult preview(@PathVariable("id") long id,
            @RequestParam("schema") @CodePointLength(min = 1, max = MAX_NAME_LENGTH) String schema,
            @RequestParam("table") @CodePointLength(min = 1, max = MAX_NAME_LENGTH) String table,
            @AuthenticationPrincipal CurrentUser user) {
        return queries.run(new TablePreviewQuery(id, schema, table),
                new QueryContext(user.id(), user.role(), QueryEntry.TABLE_PREVIEW));
    }
}

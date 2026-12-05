package org.aibi.dataset;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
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

    /**
     * {@code schema} and {@code table} are required, 1..255 characters; otherwise 400 {@code BAD_REQUEST} (the
     * operation lists no {@code VALIDATION_FAILED}). A missing one fails in parameter binding, before the role; an
     * empty or too long one is checked here, after the role, as {@code listSourceColumns} does.
     */
    @EditorOrAdmin
    @GetMapping("/api/datasources/{id}/table-preview")
    QueryResult preview(@PathVariable("id") long id, @RequestParam("schema") String schema,
            @RequestParam("table") String table, @AuthenticationPrincipal CurrentUser user) {
        requireName(schema);
        requireName(table);
        return queries.run(new TablePreviewQuery(id, schema, table),
                new QueryContext(user.id(), user.role(), QueryEntry.TABLE_PREVIEW));
    }

    private static void requireName(String name) {
        int length = name.codePointCount(0, name.length());
        if (length < 1 || length > MAX_NAME_LENGTH) {
            throw new ApiException(ErrorCode.BAD_REQUEST);
        }
    }
}

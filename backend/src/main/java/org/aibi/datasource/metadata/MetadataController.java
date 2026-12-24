package org.aibi.datasource.metadata;

import java.util.List;

import jakarta.validation.constraints.Pattern;

import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.validation.CodePointLength;
import org.aibi.common.validation.TrimmedLength;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Metadata sync and the table tree (PRD US-16): {@code syncDatasourceMetadata} is {@code x-roles: [ADMIN]},
 * {@code listSourceTables} and {@code listSourceColumns} are {@code [ADMIN, EDITOR]}; all {@code x-owner-check: false}.
 */
@RestController
class MetadataController {

    /** openapi {@code SchemaName} / {@code TableName}: 1..255 characters. */
    static final int MAX_NAME_LENGTH = 255;

    private final MetadataSyncService service;

    MetadataController(MetadataSyncService service) {
        this.service = service;
    }

    /** {@code syncDatasourceMetadata}: synchronous, up to {@code BI_SYNC_TIMEOUT_SECONDS}. */
    @AdminOnly
    @PostMapping("/api/datasources/{id}/sync")
    DatasourceSync sync(@PathVariable("id") long id) {
        return service.sync(id);
    }

    /**
     * {@code listSourceTables}. {@code q} follows openapi {@code Q} (PRD §2.6): stripped, at most 64 characters, else
     * 400 {@code VALIDATION_FAILED}. Both parameters are checked before the role (PRD §2.5).
     */
    @EditorOrAdmin
    @GetMapping("/api/datasources/{id}/tables")
    SourceTables.TableList tables(@PathVariable("id") long id,
            @RequestParam(name = "q", required = false)
            @TrimmedLength(min = 0, max = 64, message = "最长 64 个字符") String q,
            @RequestParam(name = "schema", required = false)
            @CodePointLength(max = MAX_NAME_LENGTH, message = "最长 255 个字符") String schema,
            @AuthenticationPrincipal CurrentUser user) {
        return service.tables(id, q, schema, user);
    }

    /** Missing names are BAD_REQUEST. Invalid names fail validation before the role check. */
    @EditorOrAdmin
    @GetMapping("/api/datasources/{id}/columns")
    List<SourceTables.Column> columns(@PathVariable("id") long id,
            @RequestParam("schema") @CodePointLength(min = 1, max = MAX_NAME_LENGTH)
            @Pattern(regexp = "[^\\x00]*", message = "不能包含空字符") String schema,
            @RequestParam("table") @CodePointLength(min = 1, max = MAX_NAME_LENGTH)
            @Pattern(regexp = "[^\\x00]*", message = "不能包含空字符") String table,
            @AuthenticationPrincipal CurrentUser user) {
        return service.columns(id, schema, table, user);
    }
}

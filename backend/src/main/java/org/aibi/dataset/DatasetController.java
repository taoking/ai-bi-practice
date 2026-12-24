package org.aibi.dataset;

import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.validation.TrimmedLength;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.aibi.query.QueryService;
import org.aibi.query.request.DatasetPreviewQuery;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.QueryResult;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;

/**
 * {@code /api/datasets/**} (openapi tag {@code datasets}, PRD US-30..US-34). Table dataset and read endpoints are
 * {@code x-roles: [ADMIN, EDITOR]}; SQL dataset create / dry-run / update-sql endpoints are {@code x-roles: [ADMIN]}.
 */
@RestController
class DatasetController {

    private final DatasetService service;
    private final SqlDatasetService sqlService;
    private final QueryService queries;

    DatasetController(DatasetService service, SqlDatasetService sqlService, QueryService queries) {
        this.service = service;
        this.sqlService = sqlService;
        this.queries = queries;
    }

    /**
     * {@code listDatasets}: an EDITOR only sees those on datasources they may use (US-95). {@code datasourceId} narrows
     * to one datasource and must be positive (400 before 403).
     */
    @EditorOrAdmin
    @GetMapping("/api/datasets")
    PageResult<DatasetResponse.Summary> list(@SortWhitelist(DatasetSort.class) PageQuery query,
            @RequestParam(name = "datasourceId", required = false) @Positive(message = "必须是正整数") Long datasourceId,
            @AuthenticationPrincipal CurrentUser user) {
        return service.list(query, datasourceId, user);
    }

    /** {@code createTableDataset}: 201. */
    @EditorOrAdmin
    @PostMapping(path = "/api/datasets", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<DatasetResponse> createTable(@Valid @RequestBody DatasetRequests.CreateTable body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createTable(body, user));
    }

    /** {@code createSqlDataset}: ADMIN only, 201 (PRD US-33). */
    @AdminOnly
    @PostMapping(path = "/api/datasets/sql", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<DatasetResponse> createSql(@Valid @RequestBody DatasetRequests.CreateSql body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(sqlService.create(body, user));
    }

    /** {@code dryRunSql}: ADMIN only, 200 (PRD US-33, US-34). */
    @AdminOnly
    @PostMapping(path = "/api/datasets/sql/dry-run", consumes = MediaType.APPLICATION_JSON_VALUE)
    QueryResult dryRunSql(@Valid @RequestBody DatasetRequests.SqlDryRun body,
            @AuthenticationPrincipal CurrentUser user) {
        return sqlService.dryRun(body, user);
    }

    /** {@code getDataset}. */
    @EditorOrAdmin
    @GetMapping("/api/datasets/{id}")
    DatasetResponse get(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.get(id, user);
    }

    /** {@code updateDataset}. */
    @EditorOrAdmin
    @PutMapping(path = "/api/datasets/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    DatasetResponse update(@PathVariable("id") long id, @Valid @RequestBody DatasetRequests.Update body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }

    /** {@code deleteDataset}: 204. */
    @EditorOrAdmin
    @DeleteMapping("/api/datasets/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> delete(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        service.delete(id, user);
        return ResponseEntity.noContent().build();
    }

    /** {@code updateDatasetSql}: ADMIN only, 200 (PRD US-33). */
    @AdminOnly
    @PutMapping(path = "/api/datasets/{id}/sql", consumes = MediaType.APPLICATION_JSON_VALUE)
    DatasetResponse updateSql(@PathVariable("id") long id, @Valid @RequestBody DatasetRequests.UpdateSql body,
            @AuthenticationPrincipal CurrentUser user) {
        return sqlService.updateSql(id, body, user);
    }

    /** {@code previewDataset}: first 100 rows of the visible fields, headers labelled with display names. */
    @EditorOrAdmin
    @GetMapping("/api/datasets/{id}/preview")
    QueryResult preview(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return queries.run(new DatasetPreviewQuery(id),
                new QueryContext(user.id(), user.role(), QueryEntry.DATASET_PREVIEW));
    }

    /**
     * {@code listDatasetFieldValues} (PRD US-35): distinct non-null values of a dataset field in ascending order,
     * capped by {@code BI_FIELD_VALUES_LIMIT}. {@code q} is checked before the role annotation (PRD §2.5).
     */
    @EditorOrAdmin
    @GetMapping("/api/datasets/{id}/fields/{fieldId}/values")
    FieldValues fieldValues(@PathVariable("id") long id, @PathVariable("fieldId") long fieldId,
            @RequestParam(name = "q", required = false)
            @TrimmedLength(min = 0, max = 64, message = "最长 64 个字符") String q,
            @AuthenticationPrincipal CurrentUser user) {
        return queries.listFieldValues(FieldValuesQuery.dataset(id, fieldId, q),
                new QueryContext(user.id(), user.role(), QueryEntry.FIELD_VALUES));
    }
}

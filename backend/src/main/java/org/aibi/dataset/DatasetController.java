package org.aibi.dataset;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.aibi.query.QueryService;
import org.aibi.query.request.DatasetPreviewQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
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
 * {@code /api/datasets/**} (openapi tag {@code datasets}, PRD US-30..US-32). Every operation is
 * {@code x-roles: [ADMIN, EDITOR]}; update and delete are {@code x-owner-check: true} (checked in the service).
 */
@RestController
class DatasetController {

    private final DatasetService service;
    private final QueryService queries;

    DatasetController(DatasetService service, QueryService queries) {
        this.service = service;
        this.queries = queries;
    }

    /** {@code listDatasets}; {@code datasourceId} narrows to one datasource and must be positive (400 before 403). */
    @EditorOrAdmin
    @GetMapping("/api/datasets")
    PageResult<DatasetResponse.Summary> list(@SortWhitelist(DatasetSort.class) PageQuery query,
            @RequestParam(name = "datasourceId", required = false) @Positive(message = "必须是正整数") Long datasourceId) {
        return service.list(query, datasourceId);
    }

    /** {@code createTableDataset}: 201. */
    @EditorOrAdmin
    @PostMapping(path = "/api/datasets", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<DatasetResponse> createTable(@Valid @RequestBody DatasetRequests.CreateTable body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.createTable(body, user));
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

    /** {@code previewDataset}: first 100 rows of the visible fields, headers labelled with display names. */
    @EditorOrAdmin
    @GetMapping("/api/datasets/{id}/preview")
    QueryResult preview(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return queries.run(new DatasetPreviewQuery(id),
                new QueryContext(user.id(), user.role(), QueryEntry.DATASET_PREVIEW));
    }
}

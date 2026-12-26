package org.aibi.datasource;

import jakarta.validation.Valid;

import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.datasource.test.ConnectionTestResult;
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

/**
 * {@code /api/datasources/**} (openapi tag {@code datasources}, PRD US-10..US-14). Reads are
 * {@code x-roles: [ADMIN, EDITOR]}, writes {@code [ADMIN]}; every operation is {@code x-owner-check: false}.
 * Metadata sync, tables and preview arrive with Sprint 3.
 */
@RestController
public class DatasourceController {

    private final ConnectionTestService connectionTests;
    private final DatasourceService service;

    DatasourceController(ConnectionTestService connectionTests, DatasourceService service) {
        this.connectionTests = connectionTests;
        this.service = service;
    }

    /** {@code listDatasources}: an EDITOR only sees the ones they may use (US-95). */
    @EditorOrAdmin
    @GetMapping("/api/datasources")
    PageResult<DatasourceResponse> list(@SortWhitelist(DatasourceSort.class) PageQuery query,
            @RequestParam(name = "accessMode", required = false) DatasourceAccessMode accessMode,
            @AuthenticationPrincipal CurrentUser user) {
        return service.list(query, accessMode, user);
    }

    /** {@code createDatasource}: 201. */
    @AdminOnly
    @PostMapping(path = "/api/datasources", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<DatasourceResponse> create(@Valid @RequestBody DatasourceRequests.Create body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(body, user));
    }

    /** {@code getDatasource}. */
    @EditorOrAdmin
    @GetMapping("/api/datasources/{id}")
    DatasourceResponse get(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.get(id, user);
    }

    /** {@code updateDatasource}. */
    @AdminOnly
    @PutMapping(path = "/api/datasources/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    DatasourceResponse update(@PathVariable("id") long id, @Valid @RequestBody DatasourceRequests.Update body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }

    /** {@code deleteDatasource}: 204. */
    @AdminOnly
    @DeleteMapping("/api/datasources/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> delete(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        service.delete(id, user);
        return ResponseEntity.noContent().build();
    }

    /**
     * POST /api/datasources/connection-test (openapi {@code testDatasourceConnection}, US-11, US-12): always
     * 200 with the result in the body; 400 only for invalid parameters.
     */
    @AdminOnly
    @PostMapping("/api/datasources/connection-test")
    ConnectionTestResult testConnection(@Valid @RequestBody ConnectionTestRequest request) {
        return connectionTests.test(request);
    }
}

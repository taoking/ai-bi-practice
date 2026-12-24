package org.aibi.datasource.access;

import org.aibi.common.security.AdminOnly;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/** {@code /api/datasources/{id}/access} (PRD US-95), both {@code x-roles: [ADMIN]}. */
@RestController
class DatasourceAccessController {

    private final DatasourceAccessService service;

    DatasourceAccessController(DatasourceAccessService service) {
        this.service = service;
    }

    /** {@code getDatasourceAccess}. */
    @AdminOnly
    @GetMapping("/api/datasources/{id}/access")
    DatasourceAccessSettings get(@PathVariable("id") long id) {
        return service.get(id);
    }

    /** {@code updateDatasourceAccess}. */
    @AdminOnly
    @PutMapping(path = "/api/datasources/{id}/access", consumes = MediaType.APPLICATION_JSON_VALUE)
    DatasourceAccessSettings update(@PathVariable("id") long id, @Valid @RequestBody DatasourceAccessUpdateRequest body) {
        return service.update(id, body);
    }
}

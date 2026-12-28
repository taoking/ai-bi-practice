package org.aibi.chart;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.security.ResourceVisibilitySettings;
import org.aibi.common.security.ResourceVisibilityUpdateRequest;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/**
 * {@code /api/charts/{id}/visibility} (PRD US-98), both for ADMINs and the EDITOR who owns the chart
 * ({@code x-owner-check: true} enforced in {@link ChartVisibilityService}).
 */
@RestController
class ChartVisibilityController {

    private final ChartVisibilityService service;

    ChartVisibilityController(ChartVisibilityService service) {
        this.service = service;
    }

    /** {@code getChartVisibility}. */
    @EditorOrAdmin
    @GetMapping("/api/charts/{id}/visibility")
    ResourceVisibilitySettings get(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.get(id, user);
    }

    /** {@code updateChartVisibility}. */
    @EditorOrAdmin
    @PutMapping(path = "/api/charts/{id}/visibility", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResourceVisibilitySettings update(@PathVariable("id") long id,
            @Valid @RequestBody ResourceVisibilityUpdateRequest body, @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }
}

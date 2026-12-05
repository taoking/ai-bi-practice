package org.aibi.chart;

import org.aibi.common.security.AnyRole;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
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
 * {@code /api/charts/**} (openapi tag {@code charts}, PRD US-51, US-49).
 *
 * <p>Stage 1 exposes the 5 CRUD endpoints; Stage 2 adds {@code POST /api/charts/preview} and
 * {@code GET /api/charts/{id}/data} once #142's spec query entry lands on {@code main}.
 */
@RestController
class ChartController {

    private final ChartService service;

    ChartController(ChartService service) {
        this.service = service;
    }

    /** {@code listCharts}: all roles; optional {@code datasetId} and {@code chartType} filters. */
    @AnyRole
    @GetMapping("/api/charts")
    PageResult<ChartResponse.Summary> list(
            @SortWhitelist(ChartSort.class) PageQuery query,
            @RequestParam(name = "datasetId", required = false) @Positive(message = "必须是正整数") Long datasetId,
            @RequestParam(name = "chartType", required = false) ChartType chartType) {
        return service.list(query, datasetId, chartType);
    }

    /** {@code createChart}: ADMIN and EDITOR; 201. */
    @EditorOrAdmin
    @PostMapping(path = "/api/charts", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<ChartResponse> create(@Valid @RequestBody ChartRequests.Create body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(body, user));
    }

    /** {@code getChart}: all roles. */
    @AnyRole
    @GetMapping("/api/charts/{id}")
    ChartResponse get(@PathVariable("id") long id) {
        return service.get(id);
    }

    /** {@code updateChart}: ADMIN and EDITOR ({@code x-owner-check: true} enforced in {@link ChartService}). */
    @EditorOrAdmin
    @PutMapping(path = "/api/charts/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ChartResponse update(@PathVariable("id") long id, @Valid @RequestBody ChartRequests.Update body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }

    /** {@code deleteChart}: ADMIN and EDITOR ({@code x-owner-check: true} enforced in {@link ChartService}); 204. */
    @EditorOrAdmin
    @DeleteMapping("/api/charts/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> delete(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        service.delete(id, user);
        return ResponseEntity.noContent().build();
    }
}

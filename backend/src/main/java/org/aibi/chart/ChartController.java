package org.aibi.chart;

import java.util.List;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.AnyRole;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spec.ChartType;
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
 * {@code /api/charts/**} (openapi tag {@code charts}, PRD US-49, US-51, US-94): the 9 chart CRUD, data and "view SQL"
 * endpoints.
 */
@RestController
class ChartController {

    private final ChartService service;

    ChartController(ChartService service) {
        this.service = service;
    }

    /**
     * {@code listCharts}: all roles; optional {@code datasetId} and {@code chartType} filters. {@code datasourceId} is
     * in the contract but not implemented yet (CR-007, #488): refused for every role, never ignored.
     */
    @AnyRole
    @GetMapping("/api/charts")
    PageResult<ChartResponse.Summary> list(
            @SortWhitelist(ChartSort.class) PageQuery query,
            @RequestParam(name = "datasetId", required = false) @Positive(message = "必须是正整数") Long datasetId,
            @RequestParam(name = "chartType", required = false) ChartType chartType,
            @RequestParam(name = "datasourceId", required = false) @Positive(message = "必须是正整数") Long datasourceId) {
        if (datasourceId != null) {
            throw new ValidationFailedException(List.of(new FieldErrorItem("datasourceId", FieldErrorItem.INVALID_VALUE,
                    "暂不支持按数据源筛选")));
        }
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

    /** {@code previewChart}: ADMIN and EDITOR; runs an unsaved spec through {@code QueryService} without saving. */
    @EditorOrAdmin
    @PostMapping(path = "/api/charts/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    QueryResult preview(@Valid @RequestBody ChartRequests.Preview body, @AuthenticationPrincipal CurrentUser user) {
        return service.preview(body, user);
    }

    /** {@code previewChartSql}: ADMIN and EDITOR; the SQL of an unsaved spec, generated but not executed. */
    @EditorOrAdmin
    @PostMapping(path = "/api/charts/preview/sql", consumes = MediaType.APPLICATION_JSON_VALUE)
    GeneratedSql previewSql(@Valid @RequestBody ChartRequests.Preview body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.previewSql(body, user);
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

    /** {@code getChartData}: all roles; runs only the saved spec of the chart. */
    @AnyRole
    @GetMapping("/api/charts/{id}/data")
    QueryResult data(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.getData(id, user);
    }

    /** {@code getChartSql}: ADMIN and EDITOR, no owner check; the SQL of the saved spec, generated but not executed. */
    @EditorOrAdmin
    @GetMapping("/api/charts/{id}/sql")
    GeneratedSql sql(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.getSql(id, user);
    }
}

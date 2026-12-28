package org.aibi.chart;

import org.aibi.chart.api.ChartFile;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.AnyRole;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.security.Role;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spec.ChartType;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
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
 * {@code /api/charts/**} (openapi tag {@code charts}, PRD US-49, US-51, US-54, US-94): chart CRUD, data, export and "view SQL"
 * endpoints.
 */
@RestController
class ChartController {

    private final ChartService service;

    ChartController(ChartService service) {
        this.service = service;
    }

    /**
     * {@code listCharts}: all roles, only charts visible to them; optional {@code datasetId}, {@code chartType} and
     * {@code datasourceId} filters. Only an ADMIN may send {@code datasourceId} (US-95, 架构 §2.14.2); an invalid value
     * fails before that, while the arguments are resolved.
     */
    @AnyRole
    @GetMapping("/api/charts")
    PageResult<ChartResponse.Summary> list(
            @SortWhitelist(ChartSort.class) PageQuery query,
            @RequestParam(name = "datasetId", required = false) @Positive(message = "必须是正整数") Long datasetId,
            @RequestParam(name = "chartType", required = false) ChartType chartType,
            @RequestParam(name = "datasourceId", required = false) @Positive(message = "必须是正整数") Long datasourceId,
            @AuthenticationPrincipal CurrentUser user) {
        if (datasourceId != null && user.role() != Role.ADMIN) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        return service.list(query, datasetId, chartType, datasourceId, user);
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

    /** {@code getChart}: all roles, as far as the chart is visible to them (checked in {@link ChartService}). */
    @AnyRole
    @GetMapping("/api/charts/{id}")
    ChartResponse get(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.get(id, user);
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

    /** {@code getChartData}: like {@link #get}; runs only the saved spec of the chart. */
    @AnyRole
    @GetMapping("/api/charts/{id}/data")
    QueryResult data(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.getData(id, user);
    }

    @AnyRole
    @PostMapping(path = "/api/charts/{id}/export", produces = ChartFile.XLSX)
    ResponseEntity<byte[]> export(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        ChartFile file = service.export(id, user);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(ChartFile.XLSX)).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, file.contentDisposition()).body(file.content());
    }

    /**
     * {@code getChartSql}: ADMIN and EDITOR who may see the chart, no owner check; the SQL of the saved spec, generated
     * but not executed.
     */
    @EditorOrAdmin
    @GetMapping("/api/charts/{id}/sql")
    GeneratedSql sql(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.getSql(id, user);
    }
}

package org.aibi.dashboard;

import org.aibi.chart.api.ChartFile;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.AnyRole;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.security.Role;
import org.aibi.common.validation.TrimmedLength;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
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
 * {@code /api/dashboards/**} (openapi tag {@code dashboards}, PRD US-60～US-63, US-35, US-94): the 9
 * dashboard CRUD, chart data, export, "view SQL" and filter value endpoints. All of them only for dashboards the user
 * may see (US-98, enforced in {@link DashboardService}); the visibility itself is {@link DashboardVisibilityController}'s.
 */
@RestController
class DashboardController {

    private final DashboardService service;

    DashboardController(DashboardService service) {
        this.service = service;
    }

    /**
     * {@code listDashboards}: all roles. Only an ADMIN may send {@code datasourceId} (US-95, 架构 §2.14.2); an invalid
     * value fails before that, while the arguments are resolved.
     */
    @AnyRole
    @GetMapping("/api/dashboards")
    PageResult<DashboardResponse.Summary> list(@SortWhitelist(DashboardSort.class) PageQuery query,
            @RequestParam(name = "datasourceId", required = false) @Positive(message = "必须是正整数") Long datasourceId,
            @AuthenticationPrincipal CurrentUser user) {
        if (datasourceId != null && user.role() != Role.ADMIN) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        return service.list(query, datasourceId, user);
    }

    /** {@code createDashboard}: ADMIN and EDITOR; 201. */
    @EditorOrAdmin
    @PostMapping(path = "/api/dashboards", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<DashboardResponse> create(@Valid @RequestBody DashboardRequests.Create body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(body, user));
    }

    /** {@code getDashboard}: all roles. */
    @AnyRole
    @GetMapping("/api/dashboards/{id}")
    DashboardResponse get(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.get(id, user);
    }

    /** {@code updateDashboard}: ADMIN and EDITOR ({@code x-owner-check: true} enforced in {@link DashboardService}). */
    @EditorOrAdmin
    @PutMapping(path = "/api/dashboards/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    DashboardResponse update(@PathVariable("id") long id, @Valid @RequestBody DashboardRequests.Update body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }

    /** {@code deleteDashboard}: ADMIN and EDITOR ({@code x-owner-check: true} enforced in {@link DashboardService}); 204. */
    @EditorOrAdmin
    @DeleteMapping("/api/dashboards/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> delete(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        service.delete(id, user);
        return ResponseEntity.noContent().build();
    }

    /** {@code getDashboardChartData}: all roles; saved chart spec with dashboard filter values and cross filters. */
    @AnyRole
    @PostMapping(path = "/api/dashboards/{id}/charts/{chartId}/data", consumes = MediaType.APPLICATION_JSON_VALUE)
    QueryResult chartData(@PathVariable("id") long id, @PathVariable("chartId") long chartId,
            @Valid @RequestBody DashboardRequests.ChartData body, @AuthenticationPrincipal CurrentUser user) {
        return service.getChartData(id, chartId, body, user);
    }

    @AnyRole
    @PostMapping(path = "/api/dashboards/{id}/charts/{chartId}/export", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = ChartFile.XLSX)
    ResponseEntity<byte[]> exportChart(@PathVariable("id") long id, @PathVariable("chartId") long chartId,
            @Valid @RequestBody DashboardRequests.ChartData body, @AuthenticationPrincipal CurrentUser user) {
        ChartFile file = service.exportChart(id, chartId, body, user);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(ChartFile.XLSX)).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, file.contentDisposition()).body(file.content());
    }

    /**
     * {@code getDashboardChartSql}: ADMIN and EDITOR, no owner check; the SQL {@link #chartData} would run for the same
     * body, generated but not executed.
     */
    @EditorOrAdmin
    @PostMapping(path = "/api/dashboards/{id}/charts/{chartId}/sql", consumes = MediaType.APPLICATION_JSON_VALUE)
    GeneratedSql chartSql(@PathVariable("id") long id, @PathVariable("chartId") long chartId,
            @Valid @RequestBody DashboardRequests.ChartData body, @AuthenticationPrincipal CurrentUser user) {
        return service.getChartSql(id, chartId, body, user);
    }

    /** {@code listDashboardFilterValues}: all roles; distinct non-null values of a dashboard's {@code SELECT} filter. */
    @AnyRole
    @GetMapping("/api/dashboards/{id}/filters/{filterId}/values")
    FieldValues filterValues(@PathVariable("id") long id, @PathVariable("filterId") String filterId,
            @RequestParam(name = "q", required = false)
            @TrimmedLength(min = 0, max = 64, message = "最长 64 个字符") String q,
            @AuthenticationPrincipal CurrentUser user) {
        return service.listFilterValues(id, filterId, q, user);
    }
}

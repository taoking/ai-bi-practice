package org.aibi.report;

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
import org.aibi.report.imports.ReportTemplateImport;
import org.aibi.report.imports.TemplateImport;
import org.aibi.report.render.ReportResult;
import org.aibi.report.render.ReportSql;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpEntity;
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
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** {@code /api/reports/**} (openapi tag {@code reports}, PRD US-96, US-97, US-98). */
@RestController
class ReportController {

    static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private final ReportService service;
    private final ReportVisibilityService visibility;
    private final TemplateImport templateImport;

    ReportController(ReportService service, ReportVisibilityService visibility, TemplateImport templateImport) {
        this.service = service;
        this.visibility = visibility;
        this.templateImport = templateImport;
    }

    /**
     * {@code listReports}: all roles, each sees only what it may. Only an ADMIN may send {@code datasourceId} (US-95,
     * CR-008 §7.2); an invalid value fails with 400 before the role check, while the arguments are resolved.
     */
    @AnyRole
    @GetMapping("/api/reports")
    PageResult<ReportResponse.Summary> list(
            @SortWhitelist(ReportSort.class) PageQuery query,
            @RequestParam(name = "datasourceId", required = false) @Positive(message = "必须是正整数") Long datasourceId,
            @AuthenticationPrincipal CurrentUser user) {
        if (datasourceId != null && user.role() != Role.ADMIN) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        return service.list(query, datasourceId, user);
    }

    /** {@code createReport}: ADMIN and EDITOR; 201. */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<ReportResponse> create(@Valid @RequestBody ReportRequests.Create body,
            @AuthenticationPrincipal CurrentUser user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(body, user));
    }

    /** {@code getReport}: whoever may see it; without the template. */
    @AnyRole
    @GetMapping("/api/reports/{id}")
    ReportResponse get(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.get(id, user);
    }

    /** {@code getReportTemplate}: the owner and ADMINs. */
    @EditorOrAdmin
    @GetMapping("/api/reports/{id}/template")
    ReportResponse.TemplateDetail template(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.getTemplate(id, user);
    }

    /** {@code updateReport}: the owner and ADMINs. */
    @EditorOrAdmin
    @PutMapping(path = "/api/reports/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportResponse update(@PathVariable("id") long id, @Valid @RequestBody ReportRequests.Update body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }

    /** {@code deleteReport}: the owner and ADMINs; 204. */
    @EditorOrAdmin
    @DeleteMapping("/api/reports/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> delete(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        service.delete(id, user);
        return ResponseEntity.noContent().build();
    }

    /** {@code getReportVisibility}: the owner and ADMINs; requires no datasource grant. */
    @EditorOrAdmin
    @GetMapping("/api/reports/{id}/visibility")
    ReportVisibilitySettings getVisibility(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return visibility.get(id, user);
    }

    /** {@code updateReportVisibility}: the owner and ADMINs; opening the report to more people requires the grants. */
    @EditorOrAdmin
    @PutMapping(path = "/api/reports/{id}/visibility", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportVisibilitySettings updateVisibility(@PathVariable("id") long id,
            @Valid @RequestBody ReportRequests.VisibilityUpdate body, @AuthenticationPrincipal CurrentUser user) {
        return visibility.update(id, body, user);
    }

    /** {@code publishReport}: the owner and ADMINs; requires datasource grants on all involved datasets. */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports/{id}/publish", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportResponse publish(@PathVariable("id") long id, @Valid @RequestBody ReportRequests.VisibilityAction body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.publish(id, body, user);
    }

    /** {@code unpublishReport}: the owner and ADMINs; requires no datasource grant. */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports/{id}/unpublish", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportResponse unpublish(@PathVariable("id") long id, @Valid @RequestBody ReportRequests.VisibilityAction body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.unpublish(id, body, user);
    }

    /** {@code previewReport}: ADMIN and EDITOR; 200. */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportResult preview(@Valid @RequestBody ReportRequests.Preview body, @AuthenticationPrincipal CurrentUser user) {
        return service.preview(body, user);
    }

    /** {@code previewReportSql}: ADMIN and EDITOR; the SQL of an unsaved template, generated but not executed. */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports/preview/sql", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportSql previewSql(@Valid @RequestBody ReportRequests.Preview body, @AuthenticationPrincipal CurrentUser user) {
        return service.previewSql(body, user);
    }

    /**
     * {@code importReportTemplate}: ADMIN and EDITOR, without any grant; saves nothing. The body is the file itself and
     * has been read completely when this is called. {@code HttpEntity} and not an optional {@code @RequestBody}, with
     * which an empty body of any other type would not be a 415.
     */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports/template-import", consumes = XLSX)
    ReportTemplateImport importTemplate(HttpEntity<byte[]> file) {
        return templateImport.read(file.hasBody() ? file.getBody() : new byte[0]);
    }

    /** {@code renderReport}: all roles for published reports, owner and ADMINs for unpublished; 200. */
    @AnyRole
    @PostMapping(path = "/api/reports/{id}/render", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportResult render(@PathVariable("id") long id, @Valid @RequestBody ReportRequests.Render body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.render(id, body.parameters(), user);
    }

    /** {@code getReportSql}: the owner and ADMINs, a published report needs the grants too; not executed. */
    @EditorOrAdmin
    @PostMapping(path = "/api/reports/{id}/sql", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReportSql sql(@PathVariable("id") long id, @Valid @RequestBody ReportRequests.Render body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.getSql(id, body.parameters(), user);
    }

    /** {@code exportReport}: whoever may {@link #render}; an {@code .xlsx} file, errors are JSON as everywhere. */
    @AnyRole
    @PostMapping(path = "/api/reports/{id}/export", consumes = MediaType.APPLICATION_JSON_VALUE, produces = XLSX)
    ResponseEntity<byte[]> export(@PathVariable("id") long id, @Valid @RequestBody ReportRequests.Render body,
            @AuthenticationPrincipal CurrentUser user) {
        ReportService.ReportFile file = service.export(id, body.parameters(), user);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(XLSX)).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, file.contentDisposition()).body(file.content());
    }

    /** {@code listReportParameterValues}: distinct non-null option values of a report parameter; 200. */
    @AnyRole
    @GetMapping("/api/reports/{id}/parameters/{parameterId}/values")
    FieldValues parameterValues(
            @PathVariable("id") long id,
            @PathVariable("parameterId")
            @Pattern(regexp = "[A-Za-z0-9_-]{1,64}", message = "参数 ID 只能是 1～64 个字母、数字、下划线或连字符")
            String parameterId,
            @RequestParam(name = "q", required = false)
            @TrimmedLength(min = 0, max = 64, message = "最长 64 个字符") String q,
            @AuthenticationPrincipal CurrentUser user) {
        return service.listParameterValues(id, parameterId, q, user);
    }
}

// /api/reports/* (openapi.yaml tag `reports`, PRD US-96, US-97). One function per operation.
// list, get, render, listReportParameterValues: all roles (unpublished visibility and datasource grants enforced by backend);
// create, preview: ADMIN & EDITOR; getTemplate, update, delete: owner or ADMIN (PRD §1).
import { request } from '../http'
import type { PathParams, QueryParams, RequestBody, SuccessResponse } from '../types'

type ReportId = PathParams<'getReport'>['id']
type ParameterId = PathParams<'listReportParameterValues'>['parameterId']

/** GET /api/reports (operationId `listReports`): paged report summaries visible to the current user. */
export function listReports(
  query: QueryParams<'listReports'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listReports'>> {
  return request<SuccessResponse<'listReports'>>('GET', '/reports', { query, signal })
}

/** POST /api/reports (operationId `createReport`): create an unpublished report (US-96). */
export function createReport(body: RequestBody<'createReport'>): Promise<SuccessResponse<'createReport'>> {
  return request<SuccessResponse<'createReport'>>('POST', '/reports', { body })
}

/** POST /api/reports/preview (operationId `previewReport`): query and expand an unsaved template (US-96). */
export function previewReport(
  body: RequestBody<'previewReport'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'previewReport'>> {
  return request<SuccessResponse<'previewReport'>>('POST', '/reports/preview', { body, signal })
}

/** GET /api/reports/{id} (operationId `getReport`): report metadata without template (US-97). */
export function getReport(id: ReportId, signal?: AbortSignal): Promise<SuccessResponse<'getReport'>> {
  return request<SuccessResponse<'getReport'>>('GET', `/reports/${id}`, { signal })
}

/** PUT /api/reports/{id} (operationId `updateReport`): replace name, description and template with `version`. */
export function updateReport(
  id: ReportId,
  body: RequestBody<'updateReport'>,
): Promise<SuccessResponse<'updateReport'>> {
  return request<SuccessResponse<'updateReport'>>('PUT', `/reports/${id}`, { body })
}

/** DELETE /api/reports/{id} (operationId `deleteReport`); resolves with undefined (204). */
export function deleteReport(id: ReportId): Promise<SuccessResponse<'deleteReport'>> {
  return request<SuccessResponse<'deleteReport'>>('DELETE', `/reports/${id}`)
}

/** GET /api/reports/{id}/template (operationId `getReportTemplate`): template detail for the designer (US-96). */
export function getReportTemplate(
  id: ReportId,
  signal?: AbortSignal,
): Promise<SuccessResponse<'getReportTemplate'>> {
  return request<SuccessResponse<'getReportTemplate'>>('GET', `/reports/${id}/template`, { signal })
}

/** POST /api/reports/{id}/render (operationId `renderReport`): query and expand a saved report (US-97). */
export function renderReport(
  id: ReportId,
  body: RequestBody<'renderReport'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'renderReport'>> {
  return request<SuccessResponse<'renderReport'>>('POST', `/reports/${id}/render`, { body, signal })
}

/** GET /api/reports/{id}/parameters/{parameterId}/values (operationId `listReportParameterValues`): candidates (US-97). */
export function listReportParameterValues(
  id: ReportId,
  parameterId: ParameterId,
  query: QueryParams<'listReportParameterValues'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listReportParameterValues'>> {
  return request<SuccessResponse<'listReportParameterValues'>>(
    'GET',
    `/reports/${id}/parameters/${encodeURIComponent(parameterId)}/values`,
    { query, signal },
  )
}

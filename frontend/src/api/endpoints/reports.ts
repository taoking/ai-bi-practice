// /api/reports/* (openapi.yaml tag `reports`, PRD US-96, US-97). One function per operation.
// list, get, render, export, listReportParameterValues: all roles (unpublished visibility and datasource grants enforced by backend);
// create, preview, previewSql, importTemplate: ADMIN & EDITOR; getTemplate, getSql, update, delete, publish, unpublish, visibility: owner or ADMIN (PRD §1).
import { request, requestFile, type FileResponse } from '../http'
import { XLSX_MEDIA_TYPE } from '../xlsx'
import type { operations, PathParams, QueryParams, RequestBody, SuccessResponse } from '../types'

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

/** POST /api/reports/preview/sql (operationId `previewReportSql`): SQL of an unsaved template, not executed (US-94). */
export function previewReportSql(
  body: RequestBody<'previewReportSql'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'previewReportSql'>> {
  return request<SuccessResponse<'previewReportSql'>>('POST', '/reports/preview/sql', { body, signal })
}

const TEMPLATE_IMPORT_TYPE: keyof operations['importReportTemplate']['requestBody']['content'] = XLSX_MEDIA_TYPE

/** POST /api/reports/template-import (operationId `importReportTemplate`): reads an `.xlsx`, stores nothing (US-96). */
export function importReportTemplate(
  file: Blob,
  signal?: AbortSignal,
): Promise<SuccessResponse<'importReportTemplate'>> {
  return request<SuccessResponse<'importReportTemplate'>>('POST', '/reports/template-import', {
    body: file,
    contentType: TEMPLATE_IMPORT_TYPE,
    signal,
  })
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

/** POST /api/reports/{id}/sql (operationId `getReportSql`): SQL of a saved report, not executed (US-94). */
export function getReportSql(
  id: ReportId,
  body: RequestBody<'getReportSql'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'getReportSql'>> {
  return request<SuccessResponse<'getReportSql'>>('POST', `/reports/${id}/sql`, { body, signal })
}

/** POST /api/reports/{id}/publish (operationId `publishReport`): visible to every logged-in user from now on (US-97). */
export function publishReport(
  id: ReportId,
  body: RequestBody<'publishReport'>,
): Promise<SuccessResponse<'publishReport'>> {
  return request<SuccessResponse<'publishReport'>>('POST', `/reports/${id}/publish`, { body })
}

/** POST /api/reports/{id}/unpublish (operationId `unpublishReport`): owner and ADMIN only again (US-97). */
export function unpublishReport(
  id: ReportId,
  body: RequestBody<'unpublishReport'>,
): Promise<SuccessResponse<'unpublishReport'>> {
  return request<SuccessResponse<'unpublishReport'>>('POST', `/reports/${id}/unpublish`, { body })
}

/** POST /api/reports/{id}/export (operationId `exportReport`): queries again and answers with an `.xlsx` file (US-97). */
export function exportReport(
  id: ReportId,
  body: RequestBody<'exportReport'> = {},
  signal?: AbortSignal,
): Promise<FileResponse> {
  return requestFile('POST', `/reports/${id}/export`, XLSX_MEDIA_TYPE, { body, signal })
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

/** GET /api/reports/{id}/visibility (operationId `getReportVisibility`): with the whole list, in effect or not (US-98). */
export function getReportVisibility(
  id: ReportId,
  signal?: AbortSignal,
): Promise<SuccessResponse<'getReportVisibility'>> {
  return request<SuccessResponse<'getReportVisibility'>>('GET', `/reports/${id}/visibility`, { signal })
}

/** PUT /api/reports/{id}/visibility (operationId `updateReportVisibility`): replaces mode and list; shares `version` with the report. */
export function updateReportVisibility(
  id: ReportId,
  body: RequestBody<'updateReportVisibility'>,
): Promise<SuccessResponse<'updateReportVisibility'>> {
  return request<SuccessResponse<'updateReportVisibility'>>('PUT', `/reports/${id}/visibility`, { body })
}

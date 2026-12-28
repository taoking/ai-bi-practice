// /api/charts/* (openapi.yaml tag `charts`, PRD US-49～51, US-94). One function per operation.
// list, get, getData, export: all roles (VIEWER may only read saved charts); create, preview, view SQL: ADMIN & EDITOR;
// update, delete, visibility: owner or ADMIN (PRD §1).
import { request, requestFile, type FileResponse } from '../http'
import { XLSX_MEDIA_TYPE } from '../xlsx'
import type { PathParams, QueryParams, RequestBody, SuccessResponse } from '../types'

type ChartId = PathParams<'getChart'>['id']

/** GET /api/charts (operationId `listCharts`): paged chart summaries (US-51, US-70). */
export function listCharts(
  query: QueryParams<'listCharts'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listCharts'>> {
  return request<SuccessResponse<'listCharts'>>('GET', '/charts', { query, signal })
}

/** POST /api/charts (operationId `createChart`): save a new chart (US-51). */
export function createChart(body: RequestBody<'createChart'>): Promise<SuccessResponse<'createChart'>> {
  return request<SuccessResponse<'createChart'>>('POST', '/charts', { body })
}

/** GET /api/charts/{id} (operationId `getChart`): the chart with its spec. */
export function getChart(id: ChartId, signal?: AbortSignal): Promise<SuccessResponse<'getChart'>> {
  return request<SuccessResponse<'getChart'>>('GET', `/charts/${id}`, { signal })
}

/** PUT /api/charts/{id} (operationId `updateChart`): replace name, description and spec with `version`. */
export function updateChart(
  id: ChartId,
  body: RequestBody<'updateChart'>,
): Promise<SuccessResponse<'updateChart'>> {
  return request<SuccessResponse<'updateChart'>>('PUT', `/charts/${id}`, { body })
}

/** DELETE /api/charts/{id} (operationId `deleteChart`); resolves with undefined (204). */
export function deleteChart(id: ChartId): Promise<SuccessResponse<'deleteChart'>> {
  return request<SuccessResponse<'deleteChart'>>('DELETE', `/charts/${id}`)
}

/** POST /api/charts/preview (operationId `previewChart`): live query of an unsaved spec (US-49). */
export function previewChart(
  body: RequestBody<'previewChart'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'previewChart'>> {
  return request<SuccessResponse<'previewChart'>>('POST', '/charts/preview', { body, signal })
}

/** GET /api/charts/{id}/data (operationId `getChartData`): query data for a saved chart (all roles, US-51). */
export function getChartData(id: ChartId, signal?: AbortSignal): Promise<SuccessResponse<'getChartData'>> {
  return request<SuccessResponse<'getChartData'>>('GET', `/charts/${id}/data`, { signal })
}

/** POST /api/charts/preview/sql (operationId `previewChartSql`): SQL an unsaved spec would run; never executed (US-94). */
export function previewChartSql(
  body: RequestBody<'previewChartSql'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'previewChartSql'>> {
  return request<SuccessResponse<'previewChartSql'>>('POST', '/charts/preview/sql', { body, signal })
}

/** GET /api/charts/{id}/sql (operationId `getChartSql`): SQL a saved chart would run; never executed (US-94). */
export function getChartSql(id: ChartId, signal?: AbortSignal): Promise<SuccessResponse<'getChartSql'>> {
  return request<SuccessResponse<'getChartSql'>>('GET', `/charts/${id}/sql`, { signal })
}

/** POST /api/charts/{id}/export: saved chart only, no request body. */
export function exportChart(id: ChartId, signal?: AbortSignal): Promise<FileResponse> {
  return requestFile('POST', `/charts/${id}/export`, XLSX_MEDIA_TYPE, { signal })
}

/** GET /api/charts/{id}/visibility (operationId `getChartVisibility`): with the whole list, in effect or not (US-98). */
export function getChartVisibility(
  id: ChartId,
  signal?: AbortSignal,
): Promise<SuccessResponse<'getChartVisibility'>> {
  return request<SuccessResponse<'getChartVisibility'>>('GET', `/charts/${id}/visibility`, { signal })
}

/** PUT /api/charts/{id}/visibility (operationId `updateChartVisibility`): replaces mode and list; shares `version` with the chart. */
export function updateChartVisibility(
  id: ChartId,
  body: RequestBody<'updateChartVisibility'>,
): Promise<SuccessResponse<'updateChartVisibility'>> {
  return request<SuccessResponse<'updateChartVisibility'>>('PUT', `/charts/${id}/visibility`, { body })
}

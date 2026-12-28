// /api/dashboards/* (openapi.yaml tag `dashboards`, PRD US-60～63, US-35, US-94). One function per operation.
// list, get, getDashboardChartData, listDashboardFilterValues, export: all roles (VIEWER included);
// create, getDashboardChartSql: ADMIN & EDITOR; update, delete, visibility: owner or ADMIN (PRD §1).
import { request, requestFile, type FileResponse } from '../http'
import { XLSX_MEDIA_TYPE } from '../xlsx'
import type {
  DashboardFilter,
  DashboardLayoutItem,
  DashboardWriteFields,
  Name,
  PathParams,
  QueryParams,
  RequestBody,
  SuccessResponse,
} from '../types'

type DashboardId = PathParams<'getDashboard'>['id']
type ChartId = PathParams<'getDashboardChartData'>['chartId']
type FilterId = PathParams<'listDashboardFilterValues'>['filterId']

/**
 * Request body for `POST /api/dashboards` (`DashboardCreateRequest` in openapi.yaml:
 * `DashboardWriteFields` with required `name`). Composed directly from generated types because
 * openapi-typescript emits `& Record<string, never>` for an `allOf` branch that only sets `required`.
 */
export type DashboardCreatePayload = DashboardWriteFields & { name: Name }

/**
 * Request body for `PUT /api/dashboards/{id}` (`DashboardUpdateRequest` in openapi.yaml:
 * full replacement with required `name`, `layout`, `filters`, `version`).
 */
export type DashboardUpdatePayload = RequestBody<'updateDashboard'> & {
  name: Name
  layout: DashboardLayoutItem[]
  filters: DashboardFilter[]
}

/** GET /api/dashboards (operationId `listDashboards`): paged dashboard summaries (US-60, US-70). */
export function listDashboards(
  query: QueryParams<'listDashboards'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listDashboards'>> {
  return request<SuccessResponse<'listDashboards'>>('GET', '/dashboards', { query, signal })
}

/** POST /api/dashboards (operationId `createDashboard`): create a new dashboard (US-60). */
export function createDashboard(body: DashboardCreatePayload): Promise<SuccessResponse<'createDashboard'>> {
  return request<SuccessResponse<'createDashboard'>>('POST', '/dashboards', { body })
}

/** GET /api/dashboards/{id} (operationId `getDashboard`): full dashboard with layout, filters and chart summaries. */
export function getDashboard(id: DashboardId, signal?: AbortSignal): Promise<SuccessResponse<'getDashboard'>> {
  return request<SuccessResponse<'getDashboard'>>('GET', `/dashboards/${id}`, { signal })
}

/** PUT /api/dashboards/{id} (operationId `updateDashboard`): full replace with optimistic `version` (US-60～63, US-73). */
export function updateDashboard(
  id: DashboardId,
  body: DashboardUpdatePayload,
): Promise<SuccessResponse<'updateDashboard'>> {
  return request<SuccessResponse<'updateDashboard'>>('PUT', `/dashboards/${id}`, { body })
}

/** DELETE /api/dashboards/{id} (operationId `deleteDashboard`); resolves with undefined (204). */
export function deleteDashboard(id: DashboardId): Promise<SuccessResponse<'deleteDashboard'>> {
  return request<SuccessResponse<'deleteDashboard'>>('DELETE', `/dashboards/${id}`)
}

/** POST /api/dashboards/{id}/charts/{chartId}/data (operationId `getDashboardChartData`): query chart data with filters. */
export function getDashboardChartData(
  id: DashboardId,
  chartId: ChartId,
  body: RequestBody<'getDashboardChartData'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'getDashboardChartData'>> {
  return request<SuccessResponse<'getDashboardChartData'>>('POST', `/dashboards/${id}/charts/${chartId}/data`, {
    body,
    signal,
  })
}

/**
 * POST /api/dashboards/{id}/charts/{chartId}/sql (operationId `getDashboardChartSql`): SQL the chart would run
 * with the given filter values; never executed (US-94). Unlike the data request, send every filter that has a
 * value (`activeFilterValues`): the response lists those not applying to the chart in `ignoredFilterIds`.
 */
export function getDashboardChartSql(
  id: DashboardId,
  chartId: ChartId,
  body: RequestBody<'getDashboardChartSql'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'getDashboardChartSql'>> {
  return request<SuccessResponse<'getDashboardChartSql'>>('POST', `/dashboards/${id}/charts/${chartId}/sql`, {
    body,
    signal,
  })
}

/** GET /api/dashboards/{id}/filters/{filterId}/values (operationId `listDashboardFilterValues`): filter candidates (US-35, US-63). */
export function listDashboardFilterValues(
  id: DashboardId,
  filterId: FilterId,
  query: QueryParams<'listDashboardFilterValues'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listDashboardFilterValues'>> {
  return request<SuccessResponse<'listDashboardFilterValues'>>(
    'GET',
    `/dashboards/${id}/filters/${encodeURIComponent(filterId)}/values`,
    { query, signal },
  )
}

/** POST /api/dashboards/{id}/charts/{chartId}/export: query again with the displayed card's conditions. */
export function exportDashboardChart(
  id: DashboardId,
  chartId: ChartId,
  body: RequestBody<'exportDashboardChart'>,
  signal?: AbortSignal,
): Promise<FileResponse> {
  return requestFile('POST', `/dashboards/${id}/charts/${chartId}/export`, XLSX_MEDIA_TYPE, { body, signal })
}

/** GET /api/dashboards/{id}/visibility (operationId `getDashboardVisibility`): with the whole list, in effect or not (US-98). */
export function getDashboardVisibility(
  id: DashboardId,
  signal?: AbortSignal,
): Promise<SuccessResponse<'getDashboardVisibility'>> {
  return request<SuccessResponse<'getDashboardVisibility'>>('GET', `/dashboards/${id}/visibility`, { signal })
}

/** PUT /api/dashboards/{id}/visibility (operationId `updateDashboardVisibility`): replaces mode and list; shares `version` with the dashboard. */
export function updateDashboardVisibility(
  id: DashboardId,
  body: RequestBody<'updateDashboardVisibility'>,
): Promise<SuccessResponse<'updateDashboardVisibility'>> {
  return request<SuccessResponse<'updateDashboardVisibility'>>('PUT', `/dashboards/${id}/visibility`, { body })
}

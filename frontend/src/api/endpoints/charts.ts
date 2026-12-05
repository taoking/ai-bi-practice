// /api/charts/* (openapi.yaml tag `charts`, PRD US-49～51). One function per operation.
// #146 adds `getChart` (editor opens a saved chart), #147 adds `previewChart` (editor live query);
// list, create, update, delete and chart view data come with #148.
import { request } from '../http'
import type { PathParams, RequestBody, SuccessResponse } from '../types'

type ChartId = PathParams<'getChart'>['id']

/** GET /api/charts/{id} (operationId `getChart`): the chart with its spec. */
export function getChart(id: ChartId, signal?: AbortSignal): Promise<SuccessResponse<'getChart'>> {
  return request<SuccessResponse<'getChart'>>('GET', `/charts/${id}`, { signal })
}

/** POST /api/charts/preview (operationId `previewChart`): live query of an unsaved spec (US-49). */
export function previewChart(
  body: RequestBody<'previewChart'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'previewChart'>> {
  return request<SuccessResponse<'previewChart'>>('POST', '/charts/preview', { body, signal })
}

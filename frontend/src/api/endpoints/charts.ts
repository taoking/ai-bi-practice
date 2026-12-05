// /api/charts/* (openapi.yaml tag `charts`, PRD US-49～51). One function per operation.
// #146 needs only `getChart` (the editor at /charts/:id/edit opens a saved chart); list, create,
// update, delete come with #148, preview with #147, data with the chart view page (#148).
import { request } from '../http'
import type { PathParams, SuccessResponse } from '../types'

type ChartId = PathParams<'getChart'>['id']

/** GET /api/charts/{id} (operationId `getChart`): the chart with its spec. */
export function getChart(id: ChartId, signal?: AbortSignal): Promise<SuccessResponse<'getChart'>> {
  return request<SuccessResponse<'getChart'>>('GET', `/charts/${id}`, { signal })
}

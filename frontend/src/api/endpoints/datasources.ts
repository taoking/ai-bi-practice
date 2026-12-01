// /api/datasources/* (openapi.yaml tag `datasources`, PRD US-10～12). One function per operation.
// Writes and the connection test are ADMIN only; list and detail are also open to EDITOR.
// Metadata sync, schema tree and table preview (US-16, US-17) come with Sprint 3.
import { request } from '../http'
import type { PathParams, QueryParams, RequestBody, SuccessResponse } from '../types'

type DatasourceId = PathParams<'getDatasource'>['id']

/** GET /api/datasources (operationId `listDatasources`). `q` matches the name. */
export function listDatasources(
  query: QueryParams<'listDatasources'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listDatasources'>> {
  return request<SuccessResponse<'listDatasources'>>('GET', '/datasources', { query, signal })
}

/** POST /api/datasources (operationId `createDatasource`). The backend tests the connection again. */
export function createDatasource(
  body: RequestBody<'createDatasource'>,
): Promise<SuccessResponse<'createDatasource'>> {
  return request<SuccessResponse<'createDatasource'>>('POST', '/datasources', { body })
}

/** POST /api/datasources/connection-test (operationId `testDatasourceConnection`); 200 even when it fails. */
export function testDatasourceConnection(
  body: RequestBody<'testDatasourceConnection'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'testDatasourceConnection'>> {
  return request<SuccessResponse<'testDatasourceConnection'>>('POST', '/datasources/connection-test', {
    body,
    signal,
  })
}

/** GET /api/datasources/{id} (operationId `getDatasource`). No password, only `passwordSet`. */
export function getDatasource(id: DatasourceId, signal?: AbortSignal): Promise<SuccessResponse<'getDatasource'>> {
  return request<SuccessResponse<'getDatasource'>>('GET', `/datasources/${id}`, { signal })
}

/** PUT /api/datasources/{id} (operationId `updateDatasource`); `version` must be the one read. */
export function updateDatasource(
  id: DatasourceId,
  body: RequestBody<'updateDatasource'>,
): Promise<SuccessResponse<'updateDatasource'>> {
  return request<SuccessResponse<'updateDatasource'>>('PUT', `/datasources/${id}`, { body })
}

/** DELETE /api/datasources/{id} (operationId `deleteDatasource`); resolves with undefined (204). */
export function deleteDatasource(id: DatasourceId): Promise<SuccessResponse<'deleteDatasource'>> {
  return request<SuccessResponse<'deleteDatasource'>>('DELETE', `/datasources/${id}`)
}

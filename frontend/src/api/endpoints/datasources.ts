// /api/datasources/* (openapi.yaml tag `datasources`, PRD US-10～12). One function per operation.
// Writes, the connection test and metadata sync are ADMIN only; list, detail, the schema tree
// (tag `metadata`) and table preview are also open to EDITOR (US-16, US-17).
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

/** GET /api/datasources/{id}/access (operationId `getDatasourceAccess`, US-95). ADMIN only; the grants are not paged. */
export function getDatasourceAccess(
  id: DatasourceId,
  signal?: AbortSignal,
): Promise<SuccessResponse<'getDatasourceAccess'>> {
  return request<SuccessResponse<'getDatasourceAccess'>>('GET', `/datasources/${id}/access`, { signal })
}

/**
 * PUT /api/datasources/{id}/access (operationId `updateDatasourceAccess`). ADMIN only. Replaces the mode and the
 * whole list; `version` is the one of the datasource.
 */
export function updateDatasourceAccess(
  id: DatasourceId,
  body: RequestBody<'updateDatasourceAccess'>,
): Promise<SuccessResponse<'updateDatasourceAccess'>> {
  return request<SuccessResponse<'updateDatasourceAccess'>>('PUT', `/datasources/${id}/access`, { body })
}

/**
 * POST /api/datasources/{id}/sync (operationId `syncDatasourceMetadata`). Runs synchronously (up to
 * 120 s) and resolves with the sync status: 200 also when the sync failed (`FAILED`) or another one
 * is still running (`RUNNING`).
 */
export function syncDatasourceMetadata(id: DatasourceId): Promise<SuccessResponse<'syncDatasourceMetadata'>> {
  return request<SuccessResponse<'syncDatasourceMetadata'>>('POST', `/datasources/${id}/sync`)
}

/** GET /api/datasources/{id}/tables (operationId `listSourceTables`): tables and views of the last sync, not paged. */
export function listSourceTables(
  id: DatasourceId,
  query: QueryParams<'listSourceTables'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listSourceTables'>> {
  return request<SuccessResponse<'listSourceTables'>>('GET', `/datasources/${id}/tables`, { query, signal })
}

/** GET /api/datasources/{id}/columns (operationId `listSourceColumns`): columns of one table, in column order. */
export function listSourceColumns(
  id: DatasourceId,
  query: QueryParams<'listSourceColumns'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'listSourceColumns'>> {
  return request<SuccessResponse<'listSourceColumns'>>('GET', `/datasources/${id}/columns`, { query, signal })
}

/** GET /api/datasources/{id}/table-preview (operationId `previewSourceTable`): first 100 rows, unsorted. */
export function previewSourceTable(
  id: DatasourceId,
  query: QueryParams<'previewSourceTable'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'previewSourceTable'>> {
  return request<SuccessResponse<'previewSourceTable'>>('GET', `/datasources/${id}/table-preview`, { query, signal })
}

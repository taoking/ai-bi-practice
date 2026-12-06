// /api/datasets/* (openapi.yaml tag `datasets`, PRD US-30～35). One function per operation.
// ADMIN and EDITOR may view / create table datasets; rename, field edits and delete are
// owner-checked for EDITOR; SQL dataset creation, dry-run and SQL updates are ADMIN only (PRD §1).
import { request } from '../http'
import type { PathParams, QueryParams, RequestBody, SuccessResponse } from '../types'

type DatasetId = PathParams<'getDataset'>['id']
type FieldId = PathParams<'listDatasetFieldValues'>['fieldId']

/** GET /api/datasets (operationId `listDatasets`). `q` matches the name. */
export function listDatasets(
  query: QueryParams<'listDatasets'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listDatasets'>> {
  return request<SuccessResponse<'listDatasets'>>('GET', '/datasets', { query, signal })
}

/** POST /api/datasets (operationId `createTableDataset`): fields come from the synced metadata. */
export function createTableDataset(
  body: RequestBody<'createTableDataset'>,
): Promise<SuccessResponse<'createTableDataset'>> {
  return request<SuccessResponse<'createTableDataset'>>('POST', '/datasets', { body })
}

/** POST /api/datasets/sql (operationId `createSqlDataset`, ADMIN only): validates SQL and infers fields. */
export function createSqlDataset(
  body: RequestBody<'createSqlDataset'>,
): Promise<SuccessResponse<'createSqlDataset'>> {
  return request<SuccessResponse<'createSqlDataset'>>('POST', '/datasets/sql', { body })
}

/** POST /api/datasets/sql/dry-run (operationId `dryRunSql`, ADMIN only): validates SQL and returns first 100 rows. */
export function dryRunSqlDataset(
  body: RequestBody<'dryRunSql'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'dryRunSql'>> {
  return request<SuccessResponse<'dryRunSql'>>('POST', '/datasets/sql/dry-run', { body, signal })
}

/** GET /api/datasets/{id} (operationId `getDataset`): all fields, hidden ones included; `sql` is ADMIN only. */
export function getDataset(id: DatasetId, signal?: AbortSignal): Promise<SuccessResponse<'getDataset'>> {
  return request<SuccessResponse<'getDataset'>>('GET', `/datasets/${id}`, { signal })
}

/** PUT /api/datasets/{id} (operationId `updateDataset`): name, description, field metadata; with `version`. */
export function updateDataset(
  id: DatasetId,
  body: RequestBody<'updateDataset'>,
): Promise<SuccessResponse<'updateDataset'>> {
  return request<SuccessResponse<'updateDataset'>>('PUT', `/datasets/${id}`, { body })
}

/** PUT /api/datasets/{id}/sql (operationId `updateDatasetSql`, ADMIN only): updates SQL with optimistic `version`. */
export function updateSqlDatasetSql(
  id: DatasetId,
  body: RequestBody<'updateDatasetSql'>,
): Promise<SuccessResponse<'updateDatasetSql'>> {
  return request<SuccessResponse<'updateDatasetSql'>>('PUT', `/datasets/${id}/sql`, { body })
}

/** DELETE /api/datasets/{id} (operationId `deleteDataset`); resolves with undefined (204). */
export function deleteDataset(id: DatasetId): Promise<SuccessResponse<'deleteDataset'>> {
  return request<SuccessResponse<'deleteDataset'>>('DELETE', `/datasets/${id}`)
}

/** GET /api/datasets/{id}/preview (operationId `previewDataset`): first 100 rows of the visible fields, unsorted. */
export function previewDataset(id: DatasetId, signal?: AbortSignal): Promise<SuccessResponse<'previewDataset'>> {
  return request<SuccessResponse<'previewDataset'>>('GET', `/datasets/${id}/preview`, { signal })
}

/**
 * GET /api/datasets/{id}/fields/{fieldId}/values (operationId `listDatasetFieldValues`):
 * distinct non-null values in ascending order (US-35, US-52).
 */
export function listDatasetFieldValues(
  id: DatasetId,
  fieldId: FieldId,
  query: QueryParams<'listDatasetFieldValues'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listDatasetFieldValues'>> {
  return request<SuccessResponse<'listDatasetFieldValues'>>('GET', `/datasets/${id}/fields/${fieldId}/values`, {
    query,
    signal,
  })
}

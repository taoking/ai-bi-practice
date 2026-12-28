// /api/users/* (openapi.yaml tag `users`, PRD US-05). One function per operation. ADMIN only,
// except `listSelectableUsers`: ADMIN & EDITOR (US-98).
import { request } from '../http'
import type { PathParams, QueryParams, RequestBody, SuccessResponse } from '../types'

type UserId = PathParams<'getUser'>['id']

/** GET /api/users (operationId `listUsers`). `q` matches username and display name. */
export function listUsers(
  query: QueryParams<'listUsers'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listUsers'>> {
  return request<SuccessResponse<'listUsers'>>('GET', '/users', { query, signal })
}

/** GET /api/users/options (operationId `listSelectableUsers`): enabled non-ADMINs, to be given access to a resource. */
export function listSelectableUsers(
  query: QueryParams<'listSelectableUsers'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listSelectableUsers'>> {
  return request<SuccessResponse<'listSelectableUsers'>>('GET', '/users/options', { query, signal })
}

/** POST /api/users (operationId `createUser`). */
export function createUser(body: RequestBody<'createUser'>): Promise<SuccessResponse<'createUser'>> {
  return request<SuccessResponse<'createUser'>>('POST', '/users', { body })
}

/** GET /api/users/{id} (operationId `getUser`). */
export function getUser(id: UserId, signal?: AbortSignal): Promise<SuccessResponse<'getUser'>> {
  return request<SuccessResponse<'getUser'>>('GET', `/users/${id}`, { signal })
}

/** PUT /api/users/{id} (operationId `updateUser`); `version` must be the one read. */
export function updateUser(
  id: UserId,
  body: RequestBody<'updateUser'>,
): Promise<SuccessResponse<'updateUser'>> {
  return request<SuccessResponse<'updateUser'>>('PUT', `/users/${id}`, { body })
}

/** DELETE /api/users/{id} (operationId `deleteUser`); resolves with undefined (204). */
export function deleteUser(id: UserId): Promise<SuccessResponse<'deleteUser'>> {
  return request<SuccessResponse<'deleteUser'>>('DELETE', `/users/${id}`)
}

/** POST /api/users/{id}/reset-password (operationId `resetUserPassword`). */
export function resetUserPassword(
  id: UserId,
  body: RequestBody<'resetUserPassword'>,
): Promise<SuccessResponse<'resetUserPassword'>> {
  return request<SuccessResponse<'resetUserPassword'>>('POST', `/users/${id}/reset-password`, { body })
}

/** POST /api/users/{id}/enable (operationId `enableUser`). */
export function enableUser(id: UserId): Promise<SuccessResponse<'enableUser'>> {
  return request<SuccessResponse<'enableUser'>>('POST', `/users/${id}/enable`)
}

/** POST /api/users/{id}/disable (operationId `disableUser`). */
export function disableUser(id: UserId): Promise<SuccessResponse<'disableUser'>> {
  return request<SuccessResponse<'disableUser'>>('POST', `/users/${id}/disable`)
}

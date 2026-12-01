// /api/auth/* (openapi.yaml tag `auth`, ADR-004). One function per operation.
// GET /api/auth/csrf lives in api/http.ts (fetchCsrfToken) because the wrapper needs it.
import { request } from '../http'
import type { RequestBody, SuccessResponse } from '../types'

/** POST /api/auth/login (operationId `login`). */
export function login(body: RequestBody<'login'>): Promise<SuccessResponse<'login'>> {
  return request<SuccessResponse<'login'>>('POST', '/auth/login', { body })
}

/** POST /api/auth/logout (operationId `logout`); resolves with undefined (204). */
export function logout(): Promise<SuccessResponse<'logout'>> {
  return request<SuccessResponse<'logout'>>('POST', '/auth/logout')
}

/** GET /api/auth/me (operationId `getCurrentUser`). */
export function getCurrentUser(): Promise<SuccessResponse<'getCurrentUser'>> {
  return request<SuccessResponse<'getCurrentUser'>>('GET', '/auth/me')
}

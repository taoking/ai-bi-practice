// /api/auth/* (openapi.yaml tag `auth`, ADR-004). One function per operation.
// GET /api/auth/csrf lives in api/http.ts (fetchCsrfToken) because the wrapper needs it.
import { request } from '../http'
import { ApiError } from '../errors'
import { USE_FIXTURES } from '../fixtureMode'
import type { CurrentUser, RequestBody, SuccessResponse } from '../types'
import { currentUsers } from '../../test/fixtures/users'

/** POST /api/auth/login (operationId `login`). */
export function login(body: RequestBody<'login'>): Promise<SuccessResponse<'login'>> {
  if (USE_FIXTURES) return fixtures.login(body)
  return request<SuccessResponse<'login'>>('POST', '/auth/login', { body })
}

/** POST /api/auth/logout (operationId `logout`); resolves with undefined (204). */
export function logout(): Promise<SuccessResponse<'logout'>> {
  if (USE_FIXTURES) return fixtures.logout()
  return request<SuccessResponse<'logout'>>('POST', '/auth/logout')
}

/** GET /api/auth/me (operationId `getCurrentUser`). */
export function getCurrentUser(): Promise<SuccessResponse<'getCurrentUser'>> {
  if (USE_FIXTURES) return fixtures.me()
  return request<SuccessResponse<'getCurrentUser'>>('GET', '/auth/me')
}

// ---- `npm run dev:fixtures` only (架构 §3.1). Remove once the backend (#29) is in use. ----
// Any non-empty password logs in as admin / editor / viewer (src/test/fixtures/users.ts).
// The session is kept in sessionStorage so a page refresh restores it, like the real /me.

const FIXTURE_SESSION_KEY = 'bi.fixtureSession'

/** Username of the fixture session, or null (used by the users fixtures for "self" checks). */
export function fixtureSessionUsername(): string | null {
  return sessionStorage.getItem(FIXTURE_SESSION_KEY)
}

export const fixtures = {
  async login(body: RequestBody<'login'>): Promise<CurrentUser> {
    const user = Object.values(currentUsers).find(
      (u) => u.username === body.username.trim().toLowerCase(),
    )
    if (!user || body.password === '') {
      throw new ApiError(401, { code: 'BAD_CREDENTIALS', message: '用户名或密码错误' })
    }
    sessionStorage.setItem(FIXTURE_SESSION_KEY, user.username)
    return { ...user }
  },

  async logout(): Promise<undefined> {
    if (sessionStorage.getItem(FIXTURE_SESSION_KEY) === null) throw unauthenticated()
    sessionStorage.removeItem(FIXTURE_SESSION_KEY)
    return undefined
  },

  async me(): Promise<CurrentUser> {
    const username = sessionStorage.getItem(FIXTURE_SESSION_KEY)
    const user = Object.values(currentUsers).find((u) => u.username === username)
    if (!user) throw unauthenticated()
    return { ...user }
  },
}

function unauthenticated(): ApiError {
  return new ApiError(401, { code: 'UNAUTHENTICATED', message: '未登录或会话已过期' })
}

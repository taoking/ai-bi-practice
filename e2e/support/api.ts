// Thin API client over Playwright's request context: keeps the session cookie, fetches the
// CSRF token (XSRF-TOKEN cookie → X-XSRF-TOKEN header, ADR-004) and re-reads it after login.
import { expect, request, type APIRequestContext, type APIResponse } from '@playwright/test'
import { ADMIN, BASE_URL } from './env'
import { editorSeeded } from './grants'

export type Role = 'ADMIN' | 'EDITOR' | 'VIEWER'

export interface User {
  id: number
  username: string
  displayName: string
  role: Role
  enabled: boolean
  version: number
}

export interface ErrorBody {
  code: string
  message: string
  requestId: string
  details?: Record<string, unknown>
  fieldErrors?: { field: string; code: string; message: string }[]
}

type Method = 'GET' | 'POST' | 'PUT' | 'DELETE'

export class Api {
  private constructor(readonly ctx: APIRequestContext) {}

  static async anonymous(extraHTTPHeaders?: Record<string, string>): Promise<Api> {
    return new Api(await request.newContext({ baseURL: BASE_URL, extraHTTPHeaders }))
  }

  /** Logged-in session; fails the test if the login does not return 200. */
  static async login(username: string, password: string): Promise<Api> {
    const api = await Api.anonymous()
    const res = await api.tryLogin(username, password)
    expect(res.status(), `login ${username}: ${await res.text()}`).toBe(200)
    return api
  }

  static admin(): Promise<Api> {
    return Api.login(ADMIN.username, ADMIN.password)
  }

  async dispose(): Promise<void> {
    await this.ctx.dispose()
  }

  async cookie(name: string): Promise<string | undefined> {
    const state = await this.ctx.storageState()
    return state.cookies.find((c) => c.name === name)?.value
  }

  /** GET /api/auth/csrf and return the token from the cookie. */
  async refreshCsrf(): Promise<string> {
    const res = await this.ctx.get('/api/auth/csrf')
    expect(res.status()).toBe(204)
    const token = await this.cookie('XSRF-TOKEN')
    expect(token, 'XSRF-TOKEN cookie').toBeTruthy()
    return token!
  }

  /** POST /api/auth/login with a fresh CSRF token; re-reads the rotated token on success. */
  async tryLogin(username: string, password: string, headers: Record<string, string> = {}): Promise<APIResponse> {
    const token = await this.refreshCsrf()
    const res = await this.ctx.post('/api/auth/login', {
      data: { username, password },
      headers: { 'X-XSRF-TOKEN': token, ...headers },
    })
    if (res.status() === 200) await this.refreshCsrf()
    return res
  }

  /** Any call; non-GET requests carry the current CSRF token (fetched if missing). */
  async call(method: Method, path: string, data?: unknown): Promise<APIResponse> {
    const headers: Record<string, string> = {}
    if (method !== 'GET') {
      headers['X-XSRF-TOKEN'] = (await this.cookie('XSRF-TOKEN')) ?? (await this.refreshCsrf())
    }
    return this.ctx.fetch(path, { method, headers, data: data === undefined ? undefined : data })
  }

  get(path: string) {
    return this.call('GET', path)
  }
  post(path: string, data?: unknown) {
    return this.call('POST', path, data)
  }
  put(path: string, data?: unknown) {
    return this.call('PUT', path, data)
  }
  delete(path: string) {
    return this.call('DELETE', path)
  }

  // ---------- users ----------

  async createUser(u: { username: string; displayName: string; role: Role; password: string }): Promise<User> {
    const res = await this.post('/api/users', u)
    expect(res.status(), `create user ${u.username}: ${await res.text()}`).toBe(201)
    return (await res.json()) as User
  }

  async getUser(id: number): Promise<User> {
    const res = await this.get(`/api/users/${id}`)
    expect(res.status()).toBe(200)
    return (await res.json()) as User
  }
}

/** Asserts status + error code of a JSON error response (PRD §2.4). */
export async function expectError(res: APIResponse, status: number, code: string): Promise<ErrorBody> {
  const text = await res.text()
  expect(res.status(), text).toBe(status)
  const body = JSON.parse(text) as ErrorBody
  expect(body.code, text).toBe(code)
  expect(body.requestId).toBeTruthy()
  return body
}

export const PASSWORD = 'e2e-User-Passw0rd'

/**
 * Creates a user via the admin API and returns it with its password. An EDITOR may use the datasources that the same
 * session creates with `createSyncedSampleDatasource`; for one without a grant use `admin.createUser`.
 */
export async function seedUser(admin: Api, role: Role, prefix = 'e2e-'): Promise<User & { password: string }> {
  const username = `${prefix}${role.toLowerCase()}-${Date.now().toString(36)}${Math.floor(Math.random() * 1296).toString(36)}`
  const user = await admin.createUser({ username, displayName: `显示 ${username}`, role, password: PASSWORD })
  if (role === 'EDITOR') await editorSeeded(admin, user.id)
  return { ...user, password: PASSWORD }
}

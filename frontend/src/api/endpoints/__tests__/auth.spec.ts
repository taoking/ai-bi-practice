import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { fixtures, getCurrentUser, login, logout } from '../auth'
import { isApiError } from '../../errors'
import { currentUsers } from '../../../test/fixtures/users'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
  document.cookie = 'XSRF-TOKEN=t1; path=/'
  sessionStorage.clear()
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('auth endpoints (contract paths)', () => {
  it('login posts the body to /api/auth/login with the CSRF header', async () => {
    fetchMock.mockResolvedValue(json(200, currentUsers.EDITOR))

    const user = await login({ username: 'editor', password: 'secret123' })

    expect(user).toEqual(currentUsers.EDITOR)
    const [url, init] = fetchMock.mock.calls[0]
    expect(url).toBe('/api/auth/login')
    expect(init?.method).toBe('POST')
    expect(JSON.parse(String(init?.body))).toEqual({ username: 'editor', password: 'secret123' })
    expect((init?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('t1')
  })

  it('logout posts to /api/auth/logout and resolves undefined on 204', async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }))

    await expect(logout()).resolves.toBeUndefined()
    expect(fetchMock.mock.calls[0][0]).toBe('/api/auth/logout')
    expect(fetchMock.mock.calls[0][1]?.method).toBe('POST')
  })

  it('getCurrentUser gets /api/auth/me', async () => {
    fetchMock.mockResolvedValue(json(200, currentUsers.VIEWER))

    await expect(getCurrentUser()).resolves.toEqual(currentUsers.VIEWER)
    expect(fetchMock.mock.calls[0][0]).toBe('/api/auth/me')
    expect(fetchMock.mock.calls[0][1]?.method).toBe('GET')
  })
})

describe('auth fixtures (dev:fixtures mode)', () => {
  it('logs in a fixture user case-insensitively and restores it via me()', async () => {
    await expect(fixtures.login({ username: ' Admin ', password: 'x' })).resolves.toEqual(
      currentUsers.ADMIN,
    )
    await expect(fixtures.me()).resolves.toEqual(currentUsers.ADMIN)
  })

  it('rejects unknown users with BAD_CREDENTIALS', async () => {
    const err = await fixtures.login({ username: 'nobody', password: 'x' }).catch((e) => e)
    expect(isApiError(err) && err.code).toBe('BAD_CREDENTIALS')
  })

  it('me() and logout() without a session reject with UNAUTHENTICATED', async () => {
    const me = await fixtures.me().catch((e) => e)
    expect(isApiError(me) && me.code).toBe('UNAUTHENTICATED')
    const out = await fixtures.logout().catch((e) => e)
    expect(isApiError(out) && out.code).toBe('UNAUTHENTICATED')
  })

  it('logout() ends the session', async () => {
    await fixtures.login({ username: 'viewer', password: 'x' })
    await fixtures.logout()
    await expect(fixtures.me()).rejects.toMatchObject({ code: 'UNAUTHENTICATED' })
  })
})

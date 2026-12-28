import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createUser,
  deleteUser,
  disableUser,
  enableUser,
  getUser,
  listSelectableUsers,
  listUsers,
  resetUserPassword,
  updateUser,
} from '../users'
import { userPage } from '../../../test/fixtures/users'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

const editor = userPage.items[1]

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
  document.cookie = 'XSRF-TOKEN=t1; path=/'
})

afterEach(() => {
  vi.unstubAllGlobals()
})

function call(i = 0): { url: string; method: string; body: unknown; headers: Record<string, string> } {
  const [url, init] = fetchMock.mock.calls[i]
  return {
    url: String(url),
    method: String(init?.method),
    body: init?.body === undefined ? undefined : JSON.parse(String(init.body)),
    headers: init?.headers as Record<string, string>,
  }
}

describe('users endpoints (contract paths)', () => {
  it('listUsers sends page, size, sort and q as query parameters, with the signal', async () => {
    fetchMock.mockResolvedValue(json(200, userPage))
    const controller = new AbortController()

    const page = await listUsers({ page: 2, size: 10, sort: 'username,asc', q: 'ad' }, controller.signal)

    expect(page).toEqual(userPage)
    expect(call().url).toBe('/api/users?page=2&size=10&sort=username%2Casc&q=ad')
    expect(call().method).toBe('GET')
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
  })

  it('listSelectableUsers asks /api/users/options, with the signal', async () => {
    const page = { items: [], page: 1, size: 50, total: 0 }
    fetchMock.mockResolvedValue(json(200, page))
    const { signal } = new AbortController()
    expect(await listSelectableUsers({ page: 1, size: 50, q: '张' }, signal)).toEqual(page)
    expect(call()).toMatchObject({ url: `/api/users/options?page=1&size=50&q=${encodeURIComponent('张')}`, method: 'GET' })
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(signal)
  })

  it('createUser posts the body with the CSRF header', async () => {
    fetchMock.mockResolvedValue(json(201, editor))
    const body = { username: 'bob', displayName: 'Bob', role: 'EDITOR' as const, password: 'Passw0rd' }

    await createUser(body)

    expect(call()).toMatchObject({ url: '/api/users', method: 'POST', body })
    expect(call().headers['X-XSRF-TOKEN']).toBe('t1')
  })

  it('getUser / updateUser use /api/users/{id}; update sends the version read', async () => {
    fetchMock.mockImplementation(async () => json(200, editor))

    await getUser(2)
    await updateUser(2, { displayName: 'E', role: 'VIEWER', version: 3 })

    expect(call(0)).toMatchObject({ url: '/api/users/2', method: 'GET' })
    expect(call(1)).toMatchObject({
      url: '/api/users/2',
      method: 'PUT',
      body: { displayName: 'E', role: 'VIEWER', version: 3 },
    })
  })

  it('deleteUser resolves undefined on 204', async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }))
    await expect(deleteUser(3)).resolves.toBeUndefined()
    expect(call()).toMatchObject({ url: '/api/users/3', method: 'DELETE', body: undefined })
  })

  it('action endpoints: reset-password, enable, disable', async () => {
    fetchMock.mockImplementation(async () => json(200, editor))

    await resetUserPassword(2, { newPassword: 'NewPassw0rd' })
    await enableUser(2)
    await disableUser(2)

    expect(call(0)).toMatchObject({
      url: '/api/users/2/reset-password',
      method: 'POST',
      body: { newPassword: 'NewPassw0rd' },
    })
    expect(call(1)).toMatchObject({ url: '/api/users/2/enable', method: 'POST', body: undefined })
    expect(call(2)).toMatchObject({ url: '/api/users/2/disable', method: 'POST', body: undefined })
  })

  it('passes 409 errors through as ApiError', async () => {
    fetchMock.mockResolvedValue(
      json(409, { code: 'VERSION_CONFLICT', message: 'x', details: { currentVersion: 4 } }),
    )
    await expect(updateUser(2, { displayName: 'E', role: 'EDITOR', version: 3 })).rejects.toMatchObject({
      code: 'VERSION_CONFLICT',
      details: { currentVersion: 4 },
    })
  })
})

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createUser,
  deleteUser,
  disableUser,
  enableUser,
  fixtures,
  getUser,
  listUsers,
  resetUserPassword,
  updateUser,
} from '../users'
import { fixtures as authFixtures } from '../auth'
import { ApiError } from '../../errors'
import { userPage } from '../../../test/fixtures/users'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

const admin = userPage.items[0]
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

describe('users fixtures (npm run dev:fixtures)', () => {
  beforeEach(async () => {
    sessionStorage.clear()
    fixtures.reset()
    await authFixtures.login({ username: 'admin', password: 'x' })
  })

  async function rejection(p: Promise<unknown>): Promise<ApiError> {
    const e = await p.then(
      () => undefined,
      (err: unknown) => err,
    )
    if (!(e instanceof ApiError)) throw new Error('expected an ApiError')
    return e
  }

  it('list: searches username and display name, sorts, pages', async () => {
    expect((await fixtures.list({ q: '编辑' })).items.map((u) => u.username)).toEqual(['editor'])
    expect((await fixtures.list({ q: 'VIEW' })).items.map((u) => u.username)).toEqual(['viewer'])
    const sorted = await fixtures.list({ sort: 'username,asc', size: 2, page: 2 })
    expect(sorted).toMatchObject({ page: 2, size: 2, total: 3 })
    expect(sorted.items.map((u) => u.username)).toEqual(['viewer'])
  })

  it('create rejects a duplicate username regardless of case', async () => {
    const e = await rejection(fixtures.create({ username: 'Admin', displayName: 'x', role: 'VIEWER', password: 'Passw0rd' }))
    expect(e.code).toBe('DUPLICATE_NAME')
    const created = await fixtures.create({ username: 'bob', displayName: ' Bob ', role: 'VIEWER', password: 'Passw0rd' })
    expect(created).toMatchObject({ username: 'bob', displayName: 'Bob', version: 0, enabled: true })
  })

  it('update checks the version and bumps it', async () => {
    const e = await rejection(fixtures.update(editor.id, { displayName: 'x', role: 'EDITOR', version: 0 }))
    expect(e.code).toBe('VERSION_CONFLICT')
    expect(e.details).toEqual({ currentVersion: editor.version })

    const updated = await fixtures.update(editor.id, { displayName: 'x', role: 'EDITOR', version: editor.version })
    expect(updated.version).toBe(editor.version + 1)
  })

  it('refuses operations on oneself with SELF_OPERATION', async () => {
    for (const p of [
      fixtures.update(admin.id, { displayName: 'a', role: 'EDITOR', version: admin.version }),
      fixtures.setEnabled(admin.id, false),
      fixtures.remove(admin.id),
    ]) {
      const e = await rejection(p)
      expect(e.code).toBe('VALIDATION_FAILED')
      expect(e.fieldErrors[0].code).toBe('SELF_OPERATION')
    }
  })

  it('RESOURCE_IN_USE when deleting a user that owns resources; others can be deleted', async () => {
    const e = await rejection(fixtures.remove(editor.id))
    expect(e.code).toBe('RESOURCE_IN_USE')
    await fixtures.remove(3)
    expect((await fixtures.list({})).total).toBe(2)
  })

  it('LAST_ADMIN when the last enabled admin would go', async () => {
    sessionStorage.clear()
    const e = await rejection(fixtures.setEnabled(admin.id, false))
    expect(e.code).toBe('LAST_ADMIN')
  })
})

// Guard behaviour against the real route table, auth store, endpoints and http.ts;
// only `fetch` is faked, standing in for the backend.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { request, setHttpHooks } from '../../api/http'
import type { ErrorCode, Role } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import { ApiError } from '../../api/errors'
import { onUnhandledRejection } from '../../utils/globalErrors'
import { installGuards } from '../guards'
import { FORBIDDEN_ROUTE, HOME_PATHS, LOGIN_ROUTE, NOT_FOUND_ROUTE, menuFor, routes } from '../routes'

const { handleApiError } = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../utils/handleError', () => ({ handleApiError }))

/** What the fake backend answers. */
const backend: { me: Role | 'expired' | 'down'; probe: 'ok' | 'expired' } = {
  me: 'expired',
  probe: 'ok',
}
const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}
const error = (status: number, code: ErrorCode) => json(status, { code, message: code })

fetchMock.mockImplementation(async (input) => {
  const url = String(input)
  if (url === '/api/auth/me') {
    if (backend.me === 'expired') return error(401, 'UNAUTHENTICATED')
    if (backend.me === 'down') return new Response('<html>502</html>', { status: 502 })
    return json(200, currentUsers[backend.me])
  }
  if (url === '/api/probe') {
    return backend.probe === 'ok' ? json(200, {}) : error(401, 'UNAUTHENTICATED')
  }
  return error(404, 'NOT_FOUND')
})

const Empty = { render: () => null }

/** Same wiring as router/index.ts + main.ts, on a memory history. */
function setup(me: typeof backend.me): Router {
  backend.me = me
  setActivePinia(createPinia())
  const router = createRouter({ history: createMemoryHistory(), routes })
  const guards = installGuards(router)
  setHttpHooks({ onUnauthenticated: guards.onUnauthenticated })
  return router
}

function meCalls(): number {
  return fetchMock.mock.calls.filter(([url]) => String(url) === '/api/auth/me').length
}

beforeEach(() => {
  fetchMock.mockClear()
  handleApiError.mockReset()
  backend.probe = 'ok'
  vi.stubGlobal('fetch', fetchMock)
})

afterEach(() => {
  vi.unstubAllGlobals()
  setHttpHooks({})
})

describe('login guard (PRD §2.1, US-03)', () => {
  it('opening /charts/7 without a session goes to /login?redirect=/charts/7', async () => {
    const router = setup('expired')

    await router.push('/charts/7')
    // Let any late redirect (e.g. from the http 401 hook) run; none may overwrite this one.
    await vi.waitFor(() => expect(meCalls()).toBe(1))
    await new Promise((r) => setTimeout(r, 0))

    expect(router.currentRoute.value.name).toBe(LOGIN_ROUTE)
    expect(router.currentRoute.value.query.redirect).toBe('/charts/7')
  })

  it('keeps query and hash of the original target', async () => {
    const router = setup('expired')
    await router.push('/dashboards/3?mode=edit#f1')
    expect(router.currentRoute.value.query.redirect).toBe('/dashboards/3?mode=edit#f1')
  })

  it('opening / without a session goes to /login without a redirect', async () => {
    const router = setup('expired')
    await router.push('/')
    expect(router.currentRoute.value.fullPath).toBe('/login')
  })

  it('restores the session from /me on page load and asks only once', async () => {
    const router = setup('EDITOR')

    await router.push('/charts/7')
    await router.push('/dashboards')

    expect(router.currentRoute.value.fullPath).toBe('/dashboards')
    expect(useAuthStore().user).toEqual(currentUsers.EDITOR)
    expect(meCalls()).toBe(1)
  })

  it('retries after a network error on the next navigation, not the login redirect', async () => {
    const router = setup('EDITOR')
    fetchMock.mockRejectedValueOnce(new TypeError('offline'))

    await router.push('/charts/7?tab=2#data')
    expect(router.currentRoute.value.query.redirect).toBe('/charts/7?tab=2#data')
    expect(document.title).toBe('登录')
    expect(meCalls()).toBe(1)

    await router.push('/charts/7?tab=2#data')
    expect(router.currentRoute.value.fullPath).toBe('/charts/7?tab=2#data')
    expect(document.title).toBe('查看图表')
    expect(meCalls()).toBe(2)
    expect(handleApiError).toHaveBeenCalledOnce()
  })

  it('keeps the last successful title when a navigation is aborted', async () => {
    const router = setup('VIEWER')
    await router.push('/users')
    expect(document.title).toBe('无权访问')
    router.beforeEach(() => false)
    await router.push('/charts')
    expect(document.title).toBe('无权访问')
  })

  it('backend down on /me: shows the error once and goes to login with the target kept', async () => {
    const router = setup('down')

    await router.push('/charts')

    expect(router.currentRoute.value.fullPath).toBe('/login?redirect=/charts')
    expect(handleApiError).toHaveBeenCalledOnce()
    expect(handleApiError.mock.calls[0][0]).toMatchObject({ code: 'BACKEND_UNAVAILABLE' })
    expect(meCalls()).toBe(1)
  })
})

describe('login page and home (US-02)', () => {
  it.each(Object.entries(HOME_PATHS) as Array<[Role, string]>)('%s lands on %s at /', async (role, home) => {
    const router = setup(role)
    await router.push('/')
    expect(router.currentRoute.value.fullPath).toBe(home)
  })

  it('logged-in user opening /login goes home', async () => {
    const router = setup('VIEWER')
    await router.push('/login')
    expect(router.currentRoute.value.fullPath).toBe('/dashboards')
  })

  it('logged-in user opening /login?redirect=/charts/1 goes there', async () => {
    const router = setup('VIEWER')
    await router.push('/login?redirect=%2Fcharts%2F1')
    expect(router.currentRoute.value.fullPath).toBe('/charts/1')
  })

  it.each(['//evil.com', '/\\evil.com', 'https://evil.com'])(
    'unsafe redirect %s goes home instead',
    async (target) => {
      const router = setup('ADMIN')
      await router.push({ path: '/login', query: { redirect: target } })
      expect(router.currentRoute.value.fullPath).toBe('/datasources')
    },
  )

  it('anonymous user sees the login page', async () => {
    const router = setup('expired')
    await router.push('/login?redirect=%2Fcharts')
    expect(router.currentRoute.value.name).toBe(LOGIN_ROUTE)
  })
})

describe('role guard (US-06)', () => {
  it.each([
    ['VIEWER', '/datasources'],
    ['VIEWER', '/users'],
    ['VIEWER', '/audit-logs'],
    ['VIEWER', '/datasets/4'],
    ['VIEWER', '/datasets/new-sql'],
    ['VIEWER', '/charts/new'],
    ['VIEWER', '/charts/7/edit'],
    ['VIEWER', '/reports/new'],
    ['VIEWER', '/reports/7/edit'],
    ['EDITOR', '/datasources'],
    ['EDITOR', '/datasources/1/edit'],
    ['EDITOR', '/datasets/new-sql'],
    ['EDITOR', '/users'],
    ['EDITOR', '/audit-logs'],
  ] as Array<[Role, string]>)('%s typing %s sees the 403 page, URL unchanged', async (role, path) => {
    const router = setup(role)
    await router.push(`${path}?q=1#x`)
    expect(router.currentRoute.value.name).toBe(FORBIDDEN_ROUTE)
    expect(router.currentRoute.value.fullPath).toBe(`${path}?q=1#x`)
  })

  it.each([
    ['ADMIN', '/datasets/new-sql'],
    ['ADMIN', '/users'],
    ['ADMIN', '/audit-logs'],
    ['EDITOR', '/datasets/new'],
    ['EDITOR', '/charts/7/edit'],
    ['EDITOR', '/reports/new'],
    ['EDITOR', '/reports/7/edit'],
    ['ADMIN', '/reports/new'],
    ['ADMIN', '/reports/7/edit'],
    ['VIEWER', '/charts/7'],
    ['VIEWER', '/dashboards/2?mode=edit'],
    ['VIEWER', '/reports'],
    ['VIEWER', '/reports/7'],
  ] as Array<[Role, string]>)('%s may open %s', async (role, path) => {
    const router = setup(role)
    await router.push(path)
    expect(router.currentRoute.value.fullPath).toBe(path)
    expect(router.currentRoute.value.name).not.toBe(FORBIDDEN_ROUTE)
  })

  it('every menu entry of a role is reachable by that role', async () => {
    for (const role of ['ADMIN', 'EDITOR', 'VIEWER'] as Role[]) {
      const router = setup(role)
      for (const item of menuFor(role)) {
        await router.push(item.path)
        expect(router.currentRoute.value.name, `${role} ${item.path}`).not.toBe(FORBIDDEN_ROUTE)
      }
    }
  })

  it('403 keeps non-ASCII path segments as typed', async () => {
    const router = setup('VIEWER')
    router.addRoute({ path: '/admin-only/:name', component: Empty, meta: { roles: ['ADMIN'] } })
    await router.push('/admin-only/销售 报表')
    expect(router.currentRoute.value.name).toBe(FORBIDDEN_ROUTE)
    // Encoded once, as for any other route; not double-encoded (%25).
    expect(router.currentRoute.value.path).toBe(encodeURI('/admin-only/销售 报表'))
  })

  it('unknown paths show 404, even without a session', async () => {
    const router = setup('expired')
    await router.push('/no/such/page')
    expect(router.currentRoute.value.name).toBe(NOT_FOUND_ROUTE)
    expect(router.currentRoute.value.fullPath).toBe('/no/such/page')
  })

  it('non-numeric ids are 404, not a page', async () => {
    const router = setup('ADMIN')
    await router.push('/charts/abc')
    expect(router.currentRoute.value.name).toBe(NOT_FOUND_ROUTE)
  })
})

describe('401 handling (架构 §3.3 step 6)', () => {
  it('401 from a request while navigating uses the target, not the page being left', async () => {
    const router = setup('EDITOR')
    router.addRoute({
      path: '/probe/:id',
      component: Empty,
      beforeEnter: async () => {
        await request('GET', '/probe')
      },
    })
    await router.push('/charts')
    backend.probe = 'expired'

    await router.push('/probe/5?tab=2').catch(() => undefined)

    await vi.waitFor(() => expect(router.currentRoute.value.name).toBe(LOGIN_ROUTE))
    expect(router.currentRoute.value.query.redirect).toBe('/probe/5?tab=2')
    expect(useAuthStore().user).toBeNull()
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('same when the guard swallows the 401 and cancels the navigation', async () => {
    const router = setup('EDITOR')
    router.addRoute({
      path: '/probe/:id',
      component: Empty,
      beforeEnter: async () => {
        try {
          await request('GET', '/probe')
          return true
        } catch {
          return false
        }
      },
    })
    await router.push('/charts')
    backend.probe = 'expired'

    await router.push('/probe/9')

    await vi.waitFor(() => expect(router.currentRoute.value.name).toBe(LOGIN_ROUTE))
    expect(router.currentRoute.value.query.redirect).toBe('/probe/9')
  })

  it('401 from a page request outside navigation uses the current page', async () => {
    const router = setup('ADMIN')
    await router.push('/users?page=2')
    backend.probe = 'expired'

    await request('GET', '/probe').catch(() => undefined)

    await vi.waitFor(() => expect(router.currentRoute.value.name).toBe(LOGIN_ROUTE))
    expect(router.currentRoute.value.query.redirect).toBe('/users?page=2')
    expect(useAuthStore().user).toBeNull()
  })

  it('after the 401 the next navigation needs a login again, without asking /me', async () => {
    const router = setup('ADMIN')
    await router.push('/users')
    backend.probe = 'expired'
    await request('GET', '/probe').catch(() => undefined)
    await vi.waitFor(() => expect(router.currentRoute.value.name).toBe(LOGIN_ROUTE))

    await router.push('/charts')

    expect(router.currentRoute.value.fullPath).toBe('/login?redirect=/charts')
    expect(meCalls()).toBe(1)
  })

  it('a non-401 error thrown by a guard is shown, without leaving for /login', async () => {
    const router = setup('EDITOR')
    router.addRoute({
      path: '/boom',
      component: Empty,
      beforeEnter: () => {
        throw new Error('boom')
      },
    })
    await router.push('/charts')

    await router.push('/boom').catch(() => undefined)
    await new Promise((r) => setTimeout(r, 0))

    expect(router.currentRoute.value.fullPath).toBe('/charts')
    expect(handleApiError).toHaveBeenCalledOnce()
  })
})

describe('guard errors are shown once (PR #56 review)', () => {
  function rejection(reason: unknown): PromiseRejectionEvent {
    const event = new Event('unhandledrejection', { cancelable: true }) as PromiseRejectionEvent
    Object.defineProperty(event, 'reason', { value: reason })
    return event
  }

  it('an un-caught router.push rejection (el-menu) does not show the error again', async () => {
    const router = setup('EDITOR')
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })
    router.addRoute({
      path: '/boom',
      component: Empty,
      beforeEnter: () => {
        throw err
      },
    })
    await router.push('/charts')

    // What el-menu does: router.push(...) without a catch. The rejection reaches the window.
    const rejected = await router.push('/boom').then(
      () => undefined,
      (e: unknown) => e,
    )
    expect(rejected).toBe(err)
    expect(handleApiError).toHaveBeenCalledOnce()

    const event = rejection(rejected)
    onUnhandledRejection(event)

    expect(handleApiError).toHaveBeenCalledOnce()
    expect(event.defaultPrevented).toBe(true)
  })

  it('an ApiError the router never saw is still shown by the unhandledrejection handler', () => {
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })
    onUnhandledRejection(rejection(err))
    expect(handleApiError).toHaveBeenCalledWith(err)
  })
})

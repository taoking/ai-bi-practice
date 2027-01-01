import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, BACKEND_UNAVAILABLE_MESSAGE } from '../errors'
import { fetchCsrfToken, readCsrfCookie, request, requestFile, setHttpHooks } from '../http'
import type { ErrorBody, ErrorCode } from '../types'

type Handler = (url: string, init: RequestInit) => Response | Promise<Response>

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()
let csrfCounter = 0

function setCookie(value: string | null): void {
  document.cookie =
    value === null
      ? 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/'
      : `XSRF-TOKEN=${value}; path=/`
}

/** Mimics GET /api/auth/csrf: writes a fresh token cookie, 204. */
function csrfEndpoint(): Response {
  csrfCounter += 1
  setCookie(`token-${csrfCounter}`)
  return new Response(null, { status: 204 })
}

function json(status: number, body: unknown, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  })
}

function errorBody(code: ErrorCode, extra: Partial<ErrorBody> = {}): ErrorBody {
  return { code, message: `msg ${code}`, requestId: `req-${code}`, ...extra }
}

/** Routes /api/auth/csrf to csrfEndpoint and everything else to `handler`. */
function route(handler: Handler): void {
  fetchMock.mockImplementation(async (input, init = {}) => {
    const url = String(input)
    if (url === '/api/auth/csrf') return csrfEndpoint()
    return handler(url, init)
  })
}

function calls(): Array<{ url: string; init: RequestInit; headers: Record<string, string> }> {
  return fetchMock.mock.calls.map(([input, init = {}]) => ({
    url: String(input),
    init,
    headers: (init.headers ?? {}) as Record<string, string>,
  }))
}

function apiCalls() {
  return calls().filter((c) => c.url !== '/api/auth/csrf')
}

function csrfCalls() {
  return calls().filter((c) => c.url === '/api/auth/csrf')
}

async function rejection(p: Promise<unknown>): Promise<unknown> {
  try {
    await p
  } catch (e) {
    return e
  }
  throw new Error('expected the promise to reject')
}

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
  setCookie(null)
  csrfCounter = 0
  setHttpHooks({})
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('request: URL and options', () => {
  it('prefixes /api, sends same-origin cookies and skips empty query values', async () => {
    route(() => json(200, { items: [] }))
    await request('GET', '/users', { query: { page: 2, size: 20, q: 'a b', sort: undefined, x: null } })

    const [c] = apiCalls()
    expect(c.url).toBe('/api/users?page=2&size=20&q=a+b')
    expect(c.init.method).toBe('GET')
    expect(c.init.credentials).toBe('same-origin')
  })

  it('omits the query string when nothing is left', async () => {
    route(() => json(200, {}))
    await request('GET', '/users', { query: { q: undefined } })
    expect(apiCalls()[0].url).toBe('/api/users')
  })

  it('sets Content-Type and a JSON body only when there is a body', async () => {
    setCookie('t')
    route(() => json(200, {}))
    await request('POST', '/users', { body: { username: 'a' } })
    await request('POST', '/users/1/disable')

    const [withBody, withoutBody] = apiCalls()
    expect(withBody.headers['Content-Type']).toBe('application/json')
    expect(withBody.init.body).toBe('{"username":"a"}')
    expect(withoutBody.headers['Content-Type']).toBeUndefined()
    expect(withoutBody.init.body).toBeUndefined()
  })

  it('passes the abort signal to fetch', async () => {
    route(() => json(200, {}))
    const controller = new AbortController()
    await request('GET', '/charts', { signal: controller.signal })
    expect(apiCalls()[0].init.signal).toBe(controller.signal)
  })
})

describe('request: success responses', () => {
  it('returns parsed JSON', async () => {
    route(() => json(200, { id: 1, username: 'admin' }))
    await expect(request('GET', '/auth/me')).resolves.toEqual({ id: 1, username: 'admin' })
  })

  it('returns undefined for 204', async () => {
    setCookie('t')
    route(() => new Response(null, { status: 204 }))
    await expect(request('POST', '/auth/logout')).resolves.toBeUndefined()
  })

  it('turns a 2xx that is not JSON into BACKEND_UNAVAILABLE', async () => {
    route(() => new Response('<html></html>', { status: 200, headers: { 'X-Request-Id': 'r1' } }))
    const err = await rejection(request('GET', '/auth/me'))
    expect(err).toBeInstanceOf(ApiError)
    expect(err).toMatchObject({ code: 'BACKEND_UNAVAILABLE', status: 200, requestId: 'r1' })
  })
})

describe('request: CSRF (PRD §2.2)', () => {
  it('does not send the CSRF header on GET and never fetches a token for it', async () => {
    route(() => json(200, {}))
    await request('GET', '/users')
    expect(apiCalls()[0].headers['X-XSRF-TOKEN']).toBeUndefined()
    expect(csrfCalls()).toHaveLength(0)
  })

  it.each(['POST', 'PUT', 'PATCH', 'DELETE'] as const)('sends the cookie value on %s', async (method) => {
    setCookie('abc')
    route(() => new Response(null, { status: 204 }))
    await request(method, '/x')
    expect(apiCalls()[0].headers['X-XSRF-TOKEN']).toBe('abc')
    expect(csrfCalls()).toHaveLength(0)
  })

  it('fetches a token first when the cookie is missing', async () => {
    route(() => new Response(null, { status: 204 }))
    await request('POST', '/auth/login', { body: { username: 'a', password: 'b' } })

    expect(calls().map((c) => c.url)).toEqual(['/api/auth/csrf', '/api/auth/login'])
    expect(apiCalls()[0].headers['X-XSRF-TOKEN']).toBe('token-1')
  })

  it('shares one token request between concurrent writes', async () => {
    route(() => new Response(null, { status: 204 }))
    await Promise.all([request('POST', '/a'), request('DELETE', '/b'), fetchCsrfToken()])
    expect(csrfCalls()).toHaveLength(1)
  })

  it('refreshes the token and retries once on CSRF_INVALID', async () => {
    setCookie('stale')
    let n = 0
    route(() => (++n === 1 ? json(403, errorBody('CSRF_INVALID')) : json(200, { ok: true })))

    await expect(request('PUT', '/users/1', { body: { version: 1 } })).resolves.toEqual({ ok: true })
    const [first, retry] = apiCalls()
    expect(first.headers['X-XSRF-TOKEN']).toBe('stale')
    expect(retry.headers['X-XSRF-TOKEN']).toBe('token-1')
    expect(retry.init.body).toBe('{"version":1}')
    expect(csrfCalls()).toHaveLength(1)
  })

  it('sends a file as it is with the given type, and the same one again after CSRF_INVALID', async () => {
    setCookie('stale')
    let n = 0
    route(() => (++n === 1 ? json(403, errorBody('CSRF_INVALID')) : json(200, { ok: true })))
    const file = new File(['PK'], 'a.xlsx', { type: 'text/plain' })

    await expect(request('POST', '/files', { body: file, contentType: 'application/x-test' })).resolves.toEqual({ ok: true })
    expect(apiCalls()).toHaveLength(2)
    for (const { init, headers } of apiCalls()) {
      expect(init.body).toBe(file)
      expect(headers['Content-Type']).toBe('application/x-test')
    }
  })

  it('throws after the single retry also fails', async () => {
    setCookie('stale')
    route(() => json(403, errorBody('CSRF_INVALID')))

    const err = await rejection(request('POST', '/users'))
    expect(err).toMatchObject({ code: 'CSRF_INVALID', status: 403 })
    expect(apiCalls()).toHaveLength(2)
    expect(csrfCalls()).toHaveLength(1)
  })

  it('does not retry other 403s', async () => {
    setCookie('t')
    route(() => json(403, errorBody('FORBIDDEN')))
    await expect(request('POST', '/users')).rejects.toMatchObject({ code: 'FORBIDDEN' })
    expect(apiCalls()).toHaveLength(1)
    expect(csrfCalls()).toHaveLength(0)
  })

  it('fetchCsrfToken surfaces network failure as BACKEND_UNAVAILABLE', async () => {
    fetchMock.mockRejectedValue(new TypeError('Failed to fetch'))
    await expect(fetchCsrfToken()).rejects.toMatchObject({ code: 'BACKEND_UNAVAILABLE' })
  })
})

describe('readCsrfCookie', () => {
  it('finds the token among other cookies and decodes it', () => {
    document.cookie = 'other=1; path=/'
    setCookie('a%2Bb')
    expect(readCsrfCookie()).toBe('a+b')
    document.cookie = 'other=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/'
  })

  it('returns undefined when absent', () => {
    expect(readCsrfCookie()).toBeUndefined()
  })
})

describe('request: error responses', () => {
  it('throws ApiError with every ErrorBody field', async () => {
    route(() =>
      json(400, errorBody('VALIDATION_FAILED', {
        fieldErrors: [{ field: 'name', code: 'REQUIRED', message: '必填' }],
      })),
    )
    const err = await rejection(request('GET', '/users'))
    expect(err).toBeInstanceOf(ApiError)
    expect(err).toMatchObject({
      status: 400,
      code: 'VALIDATION_FAILED',
      message: 'msg VALIDATION_FAILED',
      requestId: 'req-VALIDATION_FAILED',
      fieldErrors: [{ field: 'name', code: 'REQUIRED', message: '必填' }],
    })
  })

  it('keeps details', async () => {
    setCookie('t')
    route(() => json(409, errorBody('VERSION_CONFLICT', { details: { currentVersion: 7 } })))
    await expect(request('PUT', '/charts/1')).rejects.toMatchObject({
      code: 'VERSION_CONFLICT',
      details: { currentVersion: 7 },
      fieldErrors: [],
    })
  })

  it('maps a non-JSON error page to BACKEND_UNAVAILABLE with the header request id', async () => {
    route(() => new Response('<html>502</html>', { status: 502, headers: { 'X-Request-Id': 'ngx-1' } }))
    const err = await rejection(request('GET', '/users'))
    expect(err).toMatchObject({
      code: 'BACKEND_UNAVAILABLE',
      message: BACKEND_UNAVAILABLE_MESSAGE,
      status: 502,
      requestId: 'ngx-1',
    })
  })

  it('maps JSON that is not an ErrorBody to BACKEND_UNAVAILABLE', async () => {
    route(() => json(500, { error: 'Internal Server Error' }))
    await expect(request('GET', '/users')).rejects.toMatchObject({ code: 'BACKEND_UNAVAILABLE', status: 500 })
  })

  it('passes through the Nginx JSON 502 as is', async () => {
    route(() => json(502, errorBody('BACKEND_UNAVAILABLE', { message: '后端无响应' })))
    await expect(request('GET', '/users')).rejects.toMatchObject({
      code: 'BACKEND_UNAVAILABLE',
      message: '后端无响应',
      requestId: 'req-BACKEND_UNAVAILABLE',
    })
  })
})

describe('request: 401', () => {
  it('calls onUnauthenticated for UNAUTHENTICATED and still throws', async () => {
    const onUnauthenticated = vi.fn()
    setHttpHooks({ onUnauthenticated })
    route(() => json(401, errorBody('UNAUTHENTICATED')))

    await expect(request('GET', '/users')).rejects.toMatchObject({ code: 'UNAUTHENTICATED' })
    expect(onUnauthenticated).toHaveBeenCalledOnce()
  })

  it('does not call it for BAD_CREDENTIALS (login form shows the message)', async () => {
    const onUnauthenticated = vi.fn()
    setHttpHooks({ onUnauthenticated })
    setCookie('t')
    route(() => json(401, errorBody('BAD_CREDENTIALS')))

    await expect(request('POST', '/auth/login')).rejects.toMatchObject({ code: 'BAD_CREDENTIALS' })
    expect(onUnauthenticated).not.toHaveBeenCalled()
  })

  it('does not call it for other errors', async () => {
    const onUnauthenticated = vi.fn()
    setHttpHooks({ onUnauthenticated })
    route(() => json(403, errorBody('FORBIDDEN')))
    await expect(request('GET', '/users')).rejects.toBeInstanceOf(ApiError)
    expect(onUnauthenticated).not.toHaveBeenCalled()
  })
})

describe('request: network and abort', () => {
  it('maps a fetch TypeError to BACKEND_UNAVAILABLE "无法连接服务器"', async () => {
    fetchMock.mockRejectedValue(new TypeError('Failed to fetch'))
    const err = await rejection(request('GET', '/users'))
    expect(err).toBeInstanceOf(ApiError)
    expect(err).toMatchObject({ code: 'BACKEND_UNAVAILABLE', message: '无法连接服务器', status: 0 })
    expect((err as ApiError).requestId).toBeUndefined()
  })

  it('rethrows AbortError unchanged and does not call hooks', async () => {
    const onUnauthenticated = vi.fn()
    setHttpHooks({ onUnauthenticated })
    const abort = new DOMException('aborted', 'AbortError')
    fetchMock.mockRejectedValue(abort)

    await expect(request('GET', '/charts/1/data')).rejects.toBe(abort)
    expect(onUnauthenticated).not.toHaveBeenCalled()
  })

  it('rethrows AbortError raised while reading the body', async () => {
    const abort = new DOMException('aborted', 'AbortError')
    route(() => {
      const res = json(200, {})
      vi.spyOn(res, 'json').mockRejectedValue(abort)
      return res
    })
    await expect(request('GET', '/charts/1/data')).rejects.toBe(abort)
  })
})

describe('requestFile', () => {
  const XLSX = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'
  const fileResponse = (headers: Record<string, string> = {}) =>
    new Response('PK-data', { status: 200, headers: { 'Content-Type': XLSX, ...headers } })
  const exportIt = (signal?: AbortSignal) => requestFile('POST', '/reports/1/export', XLSX, { body: { a: 1 }, signal })

  it('asks for the media type, sends JSON and the CSRF token, and returns the bytes and the name', async () => {
    setCookie('t')
    route(() => fileResponse({ 'Content-Disposition': `attachment; filename="_.xlsx"; filename*=UTF-8''%E6%9C%88%E6%8A%A5.xlsx` }))
    const file = await exportIt()
    expect(await file.blob.text()).toBe('PK-data')
    expect(file.filename).toBe('月报.xlsx')
    const [c] = apiCalls()
    expect(c.headers.Accept).toBe(XLSX)
    expect(c.headers['Content-Type']).toBe('application/json')
    expect(c.headers['X-XSRF-TOKEN']).toBe('t')
    expect(c.init.body).toBe('{"a":1}')
  })

  it('reads errors as JSON', async () => {
    setCookie('t')
    route(() => json(503, errorBody('QUERY_BUSY')))
    await expect(exportIt()).rejects.toMatchObject({ status: 503, code: 'QUERY_BUSY', requestId: 'req-QUERY_BUSY' })
  })

  it('refreshes the CSRF token once and retries with the same media type', async () => {
    setCookie('old')
    let n = 0
    route(() => (++n === 1 ? json(403, errorBody('CSRF_INVALID')) : fileResponse()))
    await expect(exportIt()).resolves.toMatchObject({ filename: undefined })
    expect(csrfCalls()).toHaveLength(1)
    expect(apiCalls().map((c) => c.headers.Accept)).toEqual([XLSX, XLSX])
  })

  it('calls onUnauthenticated for an expired session', async () => {
    const onUnauthenticated = vi.fn()
    setHttpHooks({ onUnauthenticated })
    setCookie('t')
    route(() => json(401, errorBody('UNAUTHENTICATED')))
    await expect(exportIt()).rejects.toMatchObject({ code: 'UNAUTHENTICATED' })
    expect(onUnauthenticated).toHaveBeenCalledOnce()
  })

  it('does not take a page of a proxy for the file', async () => {
    setCookie('t')
    route(() => new Response('<html>', { status: 200, headers: { 'Content-Type': 'text/html' } }))
    await expect(exportIt()).rejects.toMatchObject({ code: 'BACKEND_UNAVAILABLE' })
  })

  it('a connection lost while reading is an error, an abort stays an abort', async () => {
    setCookie('t')
    const broken = (e: unknown) => {
      const res = fileResponse()
      vi.spyOn(res, 'blob').mockRejectedValue(e)
      return res
    }
    route(() => broken(new TypeError('network')))
    await expect(exportIt()).rejects.toMatchObject({ code: 'BACKEND_UNAVAILABLE' })
    const abort = new DOMException('aborted', 'AbortError')
    route(() => broken(abort))
    expect(await rejection(exportIt())).toBe(abort)
  })
})

// fetch wrapper used by every api/endpoints/* function (架构 §3.3, PRD §2.2, US-71).
// Shared file (架构 §5.4): one frontend issue at a time.
import { filenameFromContentDisposition } from '../utils/download'
import { ApiError, backendUnavailable, isAbortError, isApiError, isErrorBody } from './errors'

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
export type QueryValue = string | number | boolean | null | undefined

export interface RequestOptions {
  /** `undefined` / `null` entries are left out. */
  query?: Record<string, QueryValue>
  /** Sent as JSON, a `Blob` with `contentType` as it is; leave out for requests without a body. */
  body?: unknown
  /** Of a `Blob` as `body`. Its own `type` is not used: browsers may leave that of a file empty. */
  contentType?: string
  signal?: AbortSignal
}

export const API_BASE = '/api'
export const CSRF_COOKIE = 'XSRF-TOKEN'
export const CSRF_HEADER = 'X-XSRF-TOKEN'
export const REQUEST_ID_HEADER = 'X-Request-Id'

export interface HttpHooks {
  /**
   * 401 `UNAUTHENTICATED` (session missing or expired). Not called for `BAD_CREDENTIALS`.
   * main.ts wires it to "clear auth, go to /login?redirect=<current path>".
   * The ApiError is still thrown afterwards so the caller stops.
   */
  onUnauthenticated?: () => void
}

let hooks: HttpHooks = {}

export function setHttpHooks(next: HttpHooks): void {
  hooks = next
}

/** Value of the `XSRF-TOKEN` cookie written by the backend (ADR-004 §8); undefined if absent. */
export function readCsrfCookie(): string | undefined {
  for (const part of document.cookie.split(';')) {
    const eq = part.indexOf('=')
    if (eq < 0 || part.slice(0, eq).trim() !== CSRF_COOKIE) continue
    const raw = part.slice(eq + 1).trim()
    if (raw === '') return undefined
    try {
      return decodeURIComponent(raw)
    } catch {
      return raw
    }
  }
  return undefined
}

let csrfInFlight: Promise<void> | null = null

/**
 * GET /api/auth/csrf so the backend (re)writes the `XSRF-TOKEN` cookie.
 * Call on app start, after login and after logout (ADR-004 §9). Concurrent calls share one request.
 */
export function fetchCsrfToken(): Promise<void> {
  if (!csrfInFlight) {
    csrfInFlight = send<undefined>('GET', '/auth/csrf', {}, jsonReader())
      .then(() => undefined)
      .finally(() => {
        csrfInFlight = null
      })
  }
  return csrfInFlight
}

/**
 * One API call. Resolves with the JSON body (`undefined` for 204).
 * Rejects with ApiError, or with the original AbortError when `signal` is aborted
 * (callers ignore those, see isAbortError).
 */
export function request<T>(method: HttpMethod, path: string, options: RequestOptions = {}): Promise<T> {
  return withAuthHook(() => sendWithCsrf<T>(method, path, options, jsonReader<T>()))
}

export interface FileResponse {
  blob: Blob
  /** From `Content-Disposition`, not cleaned; `undefined` when there is none. */
  filename: string | undefined
}

/**
 * One API call that answers with a file of type `mediaType`. Errors are JSON like everywhere else, and CSRF,
 * 401 and abort work as in `request`.
 */
export function requestFile(
  method: HttpMethod,
  path: string,
  mediaType: string,
  options: RequestOptions = {},
): Promise<FileResponse> {
  return withAuthHook(() => sendWithCsrf<FileResponse>(method, path, options, fileReader(mediaType)))
}

/** How to ask for and read the body of a 2xx response. `read` may throw when it is not what was asked for. */
interface ResponseReader<T> {
  accept: string
  read(res: Response): Promise<T>
}

function jsonReader<T>(): ResponseReader<T> {
  return {
    accept: 'application/json',
    read: async (res) => (res.status === 204 ? undefined : await res.json()) as T,
  }
}

function fileReader(mediaType: string): ResponseReader<FileResponse> {
  return {
    accept: mediaType,
    async read(res) {
      const type = res.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase()
      if (type !== mediaType) throw new TypeError(`unexpected Content-Type: ${type}`)
      return { blob: await res.blob(), filename: filenameFromContentDisposition(res.headers.get('Content-Disposition')) }
    },
  }
}

async function withAuthHook<T>(call: () => Promise<T>): Promise<T> {
  try {
    return await call()
  } catch (e) {
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') hooks.onUnauthenticated?.()
    throw e
  }
}

async function sendWithCsrf<T>(
  method: HttpMethod,
  path: string,
  options: RequestOptions,
  reader: ResponseReader<T>,
): Promise<T> {
  if (method === 'GET') return send<T>(method, path, options, reader)

  if (readCsrfCookie() === undefined) await fetchCsrfToken()
  try {
    return await send<T>(method, path, options, reader, readCsrfCookie())
  } catch (e) {
    if (!isApiError(e) || e.code !== 'CSRF_INVALID') throw e
    // PRD §2.2: refresh the token and retry exactly once; a second failure is thrown.
    await fetchCsrfToken()
    return send<T>(method, path, options, reader, readCsrfCookie())
  }
}

function buildUrl(path: string, query: RequestOptions['query']): string {
  let url = API_BASE + path
  if (query) {
    const params = new URLSearchParams()
    for (const [key, value] of Object.entries(query)) {
      if (value !== undefined && value !== null) params.append(key, String(value))
    }
    const qs = params.toString()
    if (qs) url += `?${qs}`
  }
  return url
}

async function send<T>(
  method: HttpMethod,
  path: string,
  options: RequestOptions,
  reader: ResponseReader<T>,
  csrfToken?: string,
): Promise<T> {
  const headers: Record<string, string> = { Accept: reader.accept }
  const init: RequestInit = { method, headers, credentials: 'same-origin', signal: options.signal }
  if (options.body !== undefined) {
    headers['Content-Type'] = options.contentType ?? 'application/json'
    init.body = options.contentType === undefined ? JSON.stringify(options.body) : (options.body as Blob)
  }
  if (csrfToken !== undefined) headers[CSRF_HEADER] = csrfToken

  let res: Response
  try {
    res = await fetch(buildUrl(path, options.query), init)
  } catch (e) {
    // Network down / connection refused surface as TypeError (US-71).
    if (isAbortError(e)) throw e
    throw backendUnavailable()
  }

  const headerRequestId = res.headers.get(REQUEST_ID_HEADER) ?? undefined

  if (res.ok) {
    try {
      return await reader.read(res)
    } catch (e) {
      if (isAbortError(e)) throw e
      // A 2xx that is not what was asked for did not come from the API (e.g. a proxy page).
      throw backendUnavailable(res.status, headerRequestId)
    }
  }

  let body: unknown
  try {
    body = await res.json()
  } catch (e) {
    if (isAbortError(e)) throw e
    body = undefined
  }
  if (isErrorBody(body)) {
    throw new ApiError(res.status, { ...body, requestId: body.requestId ?? headerRequestId })
  }
  // Not an ErrorBody (e.g. an HTML error page from a proxy): 架构 §3.3 step 4.
  throw backendUnavailable(res.status, headerRequestId)
}

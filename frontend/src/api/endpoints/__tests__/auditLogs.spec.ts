import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { auditLogPage } from '../../../test/fixtures/auditLogs'
import { listAuditLogs } from '../auditLogs'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('auditLogs endpoint (contract path)', () => {
  it('listAuditLogs sends paging, search and filters as query parameters, with the signal', async () => {
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(auditLogPage), { headers: { 'Content-Type': 'application/json' } }),
    )
    const { signal } = new AbortController()

    const page = await listAuditLogs(
      {
        page: 1,
        size: 20,
        sort: 'occurredAt,desc',
        q: 'admin',
        action: 'DATASET_UPDATED',
        targetType: 'DATASET',
        from: '2026-12-21T16:00:00.000Z',
        to: '2026-12-22T16:00:00.000Z',
      },
      signal,
    )

    expect(page).toEqual(auditLogPage)
    const [input, init] = fetchMock.mock.calls[0]
    const url = new URL(String(input), 'http://localhost')
    expect(url.pathname).toBe('/api/audit-logs')
    expect(Object.fromEntries(url.searchParams)).toEqual({
      page: '1',
      size: '20',
      sort: 'occurredAt,desc',
      q: 'admin',
      action: 'DATASET_UPDATED',
      targetType: 'DATASET',
      from: '2026-12-21T16:00:00.000Z',
      to: '2026-12-22T16:00:00.000Z',
    })
    expect(init?.method).toBe('GET')
    expect(init?.signal).toBe(signal)
  })
})

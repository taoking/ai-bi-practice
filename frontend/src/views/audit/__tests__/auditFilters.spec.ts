// Filters → query parameters of GET /api/audit-logs (US-93).
import { afterEach, describe, expect, it, vi } from 'vitest'
import { hasFilters, toAuditQuery } from '../auditFilters'

afterEach(() => {
  vi.unstubAllEnvs()
})

describe('toAuditQuery', () => {
  // `to` is exclusive, so it is the local midnight after the last day.
  it.each([
    ['Asia/Shanghai', '2026-12-20', '2026-12-22', '2026-12-19T16:00:00.000Z', '2026-12-22T16:00:00.000Z'],
    ['UTC', '2026-12-22', '2026-12-22', '2026-12-22T00:00:00.000Z', '2026-12-23T00:00:00.000Z'],
    ['UTC', '2026-12-31', '2026-12-31', '2026-12-31T00:00:00.000Z', '2027-01-01T00:00:00.000Z'],
    // Clocks go forward on this day: it has 23 hours.
    ['America/New_York', '2026-03-08', '2026-03-08', '2026-03-08T05:00:00.000Z', '2026-03-09T04:00:00.000Z'],
  ])('%s: %s to %s', (tz, first, last, from, to) => {
    vi.stubEnv('TZ', tz)
    expect(toAuditQuery({ days: [first, last] })).toEqual({ from, to })
  })

  it('sends UTC times with seconds and a Z, the only format the backend takes', () => {
    const { from, to } = toAuditQuery({ days: ['2026-12-20', '2026-12-22'] })
    for (const time of [from, to]) expect(time).toMatch(/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$/)
  })

  it('passes action and target type, and leaves out what is not set', () => {
    expect(toAuditQuery({ action: 'LOGOUT', targetType: 'USER' })).toEqual({ action: 'LOGOUT', targetType: 'USER' })
    expect(toAuditQuery({ days: undefined, action: undefined, targetType: undefined })).toEqual({})
  })
})

describe('hasFilters', () => {
  it('is true when any filter is set', () => {
    expect(hasFilters({})).toBe(false)
    expect(hasFilters({ action: undefined })).toBe(false)
    expect(hasFilters({ targetType: 'CHART' })).toBe(true)
    expect(hasFilters({ days: ['2026-12-20', '2026-12-22'] })).toBe(true)
  })
})

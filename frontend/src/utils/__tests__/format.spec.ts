import { describe, expect, it } from 'vitest'
import { formatDateTime, formatNumber, formatTimeGrain } from '../format'

describe('formatDateTime', () => {
  it('shows an API timestamp as local YYYY-MM-DD HH:mm', () => {
    const iso = '2026-11-30T08:05:00Z'
    const d = new Date(iso)
    const pad = (n: number) => String(n).padStart(2, '0')
    expect(formatDateTime(iso)).toBe(
      `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`,
    )
    expect(formatDateTime('2026-11-30T09:12:30.123Z')).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/)
  })

  it('returns unparsable input unchanged', () => {
    expect(formatDateTime('not a date')).toBe('not a date')
  })
})

describe('formatNumber (US-24)', () => {
  it('shows integers as they are, without grouping or exponent', () => {
    expect(formatNumber(0)).toBe('0')
    expect(formatNumber(9800)).toBe('9800')
    expect(formatNumber(-42)).toBe('-42')
    expect(formatNumber(1e21)).toBe('1000000000000000000000')
  })

  it('shows decimals with at most two places', () => {
    expect(formatNumber(12890.5)).toBe('12890.5')
    expect(formatNumber(7650.25)).toBe('7650.25')
    expect(formatNumber(7650.256)).toBe('7650.26')
    expect(formatNumber(2.999)).toBe('3')
    expect(formatNumber(-1.234)).toBe('-1.23')
  })

  it('never uses scientific notation for small values (ADR-007 rule 4)', () => {
    expect(formatNumber(1.234e-7)).toBe('0')
    expect(formatNumber(-0.001)).toBe('0')
    expect(formatNumber(0.125)).toBe('0.13')
  })

  it('returns non-finite numbers as String()', () => {
    expect(formatNumber(Number.NaN)).toBe('NaN')
  })
})

describe('formatTimeGrain (US-23)', () => {
  it('formats each grain from the first day of the period', () => {
    expect(formatTimeGrain('2026-01-01', 'DAY')).toBe('2026-01-01')
    expect(formatTimeGrain('2025-12-29', 'WEEK')).toBe('2025-12-29 周')
    expect(formatTimeGrain('2026-01-01', 'MONTH')).toBe('2026-01')
    expect(formatTimeGrain('2025-01-01', 'YEAR')).toBe('2025')
  })

  it('shows quarters as "YYYY Qn"', () => {
    expect(formatTimeGrain('2026-01-01', 'QUARTER')).toBe('2026 Q1')
    expect(formatTimeGrain('2026-04-01', 'QUARTER')).toBe('2026 Q2')
    expect(formatTimeGrain('2026-07-01', 'QUARTER')).toBe('2026 Q3')
    expect(formatTimeGrain('2026-10-01', 'QUARTER')).toBe('2026 Q4')
  })

  it('returns the value unchanged without a grain or when it is not YYYY-MM-DD', () => {
    expect(formatTimeGrain('2026-01-01', undefined)).toBe('2026-01-01')
    expect(formatTimeGrain('2026-01-01T00:00:00', 'MONTH')).toBe('2026-01-01T00:00:00')
  })
})

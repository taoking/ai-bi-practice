import { describe, expect, it } from 'vitest'
import { columnLabel, formatCell, formatDateTime, formatDateTimeSeconds, formatNumber, formatTimeGrain, UNSUPPORTED_CELL } from '../format'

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

describe('formatDateTimeSeconds', () => {
  it('adds the seconds, and returns unparsable input unchanged', () => {
    const iso = '2026-11-30T09:12:07.123Z'
    expect(formatDateTimeSeconds(iso)).toBe(`${formatDateTime(iso)}:07`)
    expect(formatDateTimeSeconds('not a date')).toBe('not a date')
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

describe('columnLabel', () => {
  it('adds the aggregation to measure headers only', () => {
    expect(columnLabel({ label: '金额', aggregation: 'SUM' })).toBe('金额（求和）')
    expect(columnLabel({ label: '订单号', aggregation: 'COUNT_DISTINCT' })).toBe('订单号（去重计数）')
    expect(columnLabel({ label: '区域' })).toBe('区域')
  })
})

describe('formatCell (US-24)', () => {
  it('formats each kind of value', () => {
    expect(formatCell(null, { dataType: 'STRING' })).toBe('—')
    expect(formatCell(7650.255, { dataType: 'DECIMAL' })).toBe(formatNumber(7650.255))
    expect(formatCell(12890.5, { dataType: 'DECIMAL' })).toBe('12890.5')
    expect(formatCell(true, { dataType: 'BOOLEAN' })).toBe('是')
    expect(formatCell(false, { dataType: 'BOOLEAN' })).toBe('否')
    expect(formatCell('2026-01-01', { dataType: 'DATE', timeGrain: 'QUARTER' })).toBe('2026 Q1')
    expect(formatCell('2026-01-02', { dataType: 'DATE' })).toBe('2026-01-02')
    expect(formatCell('2026-01-02T08:30:00', { dataType: 'DATETIME' })).toBe('2026-01-02 08:30:00')
    expect(formatCell('<b>华东</b>', { dataType: 'STRING' })).toBe('<b>华东</b>')
    expect(formatCell(null, { dataType: 'UNKNOWN' })).toBe(UNSUPPORTED_CELL)
    expect(formatCell('raw', { dataType: 'UNKNOWN' })).toBe('[不支持的类型]')
  })
})

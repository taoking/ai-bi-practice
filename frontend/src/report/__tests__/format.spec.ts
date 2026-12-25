import { describe, expect, it } from 'vitest'
import { UNSUPPORTED_CELL } from '../../utils/format'
import { formatReportCell, formatReportNumber, reportCellAlign } from '../format'

describe('formatReportNumber (架构 §3.7, US-97)', () => {
  it('keeps backend-rounded decimals (up to 8 places) without rounding again', () => {
    expect(formatReportNumber(0)).toBe('0')
    expect(formatReportNumber(-0)).toBe('0')
    expect(formatReportNumber(103974.7)).toBe('103974.7')
    expect(formatReportNumber(1234.56789012)).toBe('1234.56789012')
    expect(formatReportNumber(-98765.43210987)).toBe('-98765.43210987')
    expect(formatReportNumber(0.125)).toBe('0.125')
  })

  it('avoids scientific notation for tiny and huge numbers', () => {
    expect(formatReportNumber(0.00000001)).toBe('0.00000001')
    expect(formatReportNumber(-0.0000001)).toBe('-0.0000001')
    expect(formatReportNumber(1e21)).toBe('1000000000000000000000')
  })

  it('handles non-finite numbers safely', () => {
    expect(formatReportNumber(Number.NaN)).toBe('NaN')
    expect(formatReportNumber(Number.POSITIVE_INFINITY)).toBe('Infinity')
  })
})

describe('formatReportCell', () => {
  it('renders null as blank and UNKNOWN as unsupported placeholder', () => {
    expect(formatReportCell(null, { dataType: 'STRING' })).toBe('')
    expect(formatReportCell(null, { dataType: 'DECIMAL' })).toBe('')
    expect(formatReportCell(null, undefined)).toBe('')
    expect(formatReportCell(null, { dataType: 'UNKNOWN' })).toBe(UNSUPPORTED_CELL)
  })

  it('reuses formatTimeGrain for date values with timeGrain', () => {
    expect(formatReportCell('2026-06-01', { dataType: 'DATE', timeGrain: 'DAY' })).toBe('2026-06-01')
    expect(formatReportCell('2026-06-01', { dataType: 'DATE', timeGrain: 'WEEK' })).toBe('2026-06-01 周')
    expect(formatReportCell('2026-06-01', { dataType: 'DATE', timeGrain: 'MONTH' })).toBe('2026-06')
    expect(formatReportCell('2026-04-01', { dataType: 'DATE', timeGrain: 'QUARTER' })).toBe('2026 Q2')
    expect(formatReportCell('2026-01-01', { dataType: 'DATE', timeGrain: 'YEAR' })).toBe('2026')
    expect(formatReportCell('2026-06-15', { dataType: 'DATE' })).toBe('2026-06-15')
  })

  it('formats booleans, datetimes, numbers and raw strings as plain text', () => {
    expect(formatReportCell(true, { dataType: 'BOOLEAN' })).toBe('是')
    expect(formatReportCell(false, { dataType: 'BOOLEAN' })).toBe('否')
    expect(formatReportCell('2026-06-15T08:30:00', { dataType: 'DATETIME' })).toBe('2026-06-15 08:30:00')
    expect(formatReportCell(1234.56789012, { dataType: 'DECIMAL' })).toBe('1234.56789012')
    expect(formatReportCell('<img src=x onerror=alert(1)>', { dataType: 'STRING' })).toBe('<img src=x onerror=alert(1)>')
  })
})

describe('reportCellAlign', () => {
  it('right-aligns numeric types and left-aligns all other types', () => {
    expect(reportCellAlign('INTEGER')).toBe('right')
    expect(reportCellAlign('DECIMAL')).toBe('right')
    expect(reportCellAlign('STRING')).toBe('left')
    expect(reportCellAlign('DATE')).toBe('left')
    expect(reportCellAlign('DATETIME')).toBe('left')
    expect(reportCellAlign('BOOLEAN')).toBe('left')
    expect(reportCellAlign('UNKNOWN')).toBe('left')
    expect(reportCellAlign(undefined)).toBe('left')
  })
})

import { describe, expect, it } from 'vitest'
import {
  filterValueKind,
  formatListValues,
  isDateOnlyValue,
  parseBetweenInputs,
  parseListInput,
  parseScalarInput,
  withFilterOperator,
  withFilterValues,
} from '../filterState'

describe('filterState (US-40, US-52)', () => {
  it('classifies operators by expected value shape', () => {
    expect(filterValueKind('IS_NULL')).toBe('none')
    expect(filterValueKind('IS_NOT_NULL')).toBe('none')
    expect(filterValueKind('BETWEEN')).toBe('between')
    expect(filterValueKind('IN')).toBe('list')
    expect(filterValueKind('NOT_IN')).toBe('list')
    expect(filterValueKind('EQ')).toBe('single')
    expect(filterValueKind('CONTAINS')).toBe('single')
  })

  it('parses scalar inputs by data type and keeps invalid numbers as strings for R10 validation', () => {
    expect(parseScalarInput('', 'STRING')).toBeNull()
    expect(parseScalarInput(' 华东 ', 'STRING')).toBe(' 华东 ')
    expect(parseScalarInput('42', 'INTEGER')).toBe(42)
    expect(parseScalarInput('1.5', 'DECIMAL')).toBe(1.5)
    expect(parseScalarInput('abc', 'INTEGER')).toBe('abc')
    expect(parseScalarInput('  ', 'INTEGER')).toBeNull()
    expect(parseScalarInput('true', 'BOOLEAN')).toBe(true)
    expect(parseScalarInput('false', 'BOOLEAN')).toBe(false)
    expect(parseScalarInput('2026-01-01', 'DATE')).toBe('2026-01-01')
    expect(parseScalarInput('2026-01-01T12:30:00', 'DATETIME')).toBe('2026-01-01T12:30:00')
  })

  it('splits comma-separated IN / NOT_IN values (ASCII and Chinese commas)', () => {
    expect(parseListInput('华东, 华北，华南, ', 'STRING')).toEqual(['华东', '华北', '华南'])
    expect(parseListInput('10, 20，30', 'INTEGER')).toEqual([10, 20, 30])
    expect(parseListInput('10, bad', 'INTEGER')).toEqual([10, 'bad'])
    expect(parseListInput(' , ， ', 'STRING')).toEqual([])
    expect(formatListValues(['华东', '华北'])).toBe('华东, 华北')
  })

  it('builds BETWEEN values from start and end inputs', () => {
    expect(parseBetweenInputs('10', '20', 'INTEGER')).toEqual([10, 20])
    expect(parseBetweenInputs('10', '', 'INTEGER')).toEqual([10])
    expect(parseBetweenInputs('', '', 'INTEGER')).toEqual([])
  })

  it('detects date-only strings', () => {
    expect(isDateOnlyValue('2026-01-01')).toBe(true)
    expect(isDateOnlyValue('2026-01-01T00:00:00')).toBe(false)
    expect(isDateOnlyValue(123)).toBe(false)
  })

  it('adjusts values when switching operators', () => {
    const list = { fieldId: 101, operator: 'IN' as const, values: ['华东', '华北', '华南'] }
    expect(withFilterOperator(list, 'EQ')).toEqual({ fieldId: 101, operator: 'EQ', values: ['华东'] })
    expect(withFilterOperator(list, 'BETWEEN')).toEqual({ fieldId: 101, operator: 'BETWEEN', values: ['华东', '华北'] })
    expect(withFilterOperator(list, 'IS_NULL')).toEqual({ fieldId: 101, operator: 'IS_NULL', values: [] })
    expect(withFilterOperator(list, 'NOT_IN')).toEqual({ fieldId: 101, operator: 'NOT_IN', values: ['华东', '华北', '华南'] })
    expect(withFilterOperator(list, 'IN')).toBe(list)
    expect(withFilterValues(list, ['华东'])).toEqual({ fieldId: 101, operator: 'IN', values: ['华东'] })
  })
})

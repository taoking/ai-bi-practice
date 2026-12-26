import { describe, expect, it } from 'vitest'
import type { ReportParameterSummary } from '../../api/types'
import {
  checkParameterValue,
  effectiveValue,
  formatParameterValue,
  isEmptyParameterValue,
  parseTypedScalar,
  resolveRelativePreset,
  toRequestValue,
} from '../parameterValues'

describe('resolveRelativePreset (openapi.yaml `ReportRelativePreset`)', () => {
  // Months of different length around it.
  const today = { year: 2026, month: 2, day: 28 }

  it.each([
    ['TODAY', ['2026-02-28', '2026-02-28']],
    ['YESTERDAY', ['2026-02-27', '2026-02-27']],
    ['THIS_MONTH', ['2026-02-01', '2026-02-28']],
    ['LAST_MONTH', ['2026-01-01', '2026-01-31']],
    ['THIS_YEAR', ['2026-01-01', '2026-12-31']],
    ['LAST_YEAR', ['2025-01-01', '2025-12-31']],
    ['LAST_7_DAYS', ['2026-02-22', '2026-02-28']],
    ['LAST_30_DAYS', ['2026-01-30', '2026-02-28']],
  ] as const)('DATE_RANGE %s counts from the given day', (preset, expected) => {
    expect(resolveRelativePreset('DATE_RANGE', preset, today)).toEqual(expected)
  })

  it('YESTERDAY and LAST_7_DAYS go by the calendar across the DST change of 2026-03-08 in New York', () => {
    const dayAfter = { year: 2026, month: 3, day: 9 }
    expect(resolveRelativePreset('DATE_RANGE', 'YESTERDAY', dayAfter)).toEqual(['2026-03-08', '2026-03-08'])
    expect(resolveRelativePreset('DATE_RANGE', 'LAST_7_DAYS', dayAfter)).toEqual(['2026-03-03', '2026-03-09'])
  })

  it('MONTH crosses the year', () => {
    const newYear = { year: 2026, month: 1, day: 1 }
    expect(resolveRelativePreset('MONTH', 'THIS_MONTH', newYear)).toBe('2026-01')
    expect(resolveRelativePreset('MONTH', 'LAST_MONTH', newYear)).toBe('2025-12')
    expect(resolveRelativePreset('MONTH', 'THIS_MONTH', { year: 2025, month: 12, day: 31 })).toBe('2025-12')
    // The 31st must not skip a short month.
    expect(resolveRelativePreset('MONTH', 'LAST_MONTH', { year: 2026, month: 3, day: 31 })).toBe('2026-02')
  })
})

describe('effectiveValue', () => {
  const param: Pick<ReportParameterSummary, 'id' | 'type' | 'defaultValue'> = {
    id: 'p1',
    type: 'MULTI_SELECT',
    defaultValue: { mode: 'FIXED', value: ['华东'] },
  }
  const today = { year: 2026, month: 6, day: 30 }

  it('shows the default until the user changes it, and nothing once it is cleared', () => {
    expect(effectiveValue(param, {}, today)).toEqual(['华东'])
    expect(effectiveValue(param, { p1: ['华北'] }, today)).toEqual(['华北'])
    expect(effectiveValue(param, { p1: [] }, today)).toEqual([])
    expect(effectiveValue(param, { p1: null }, today)).toBeNull()
  })
})

describe('checkParameterValue', () => {
  it('leaves empty values to the required check', () => {
    for (const v of [null, [], [null, null]]) {
      expect(isEmptyParameterValue(v)).toBe(true)
      expect(checkParameterValue({ type: 'DATE_RANGE' }, v)).toBeNull()
    }
    expect(isEmptyParameterValue('')).toBe(false)
    expect(isEmptyParameterValue(false)).toBe(false)
    expect(isEmptyParameterValue([null, '2026-01-01'])).toBe(false)
  })

  it('limits strings to 1000 UTF-16 characters', () => {
    const shape = { type: 'SINGLE_SELECT', valueType: 'STRING' } as const
    expect(checkParameterValue(shape, 'x'.repeat(1000))).toBeNull()
    expect(checkParameterValue(shape, '😀'.repeat(500))).toBeNull()
    expect(checkParameterValue(shape, '😀'.repeat(500) + 'x')).toContain('1000')
    expect(checkParameterValue({ type: 'MULTI_SELECT', valueType: 'STRING' }, ['ok', 'x'.repeat(1001)])).toContain('1000')
  })

  it('refuses numbers JavaScript would send rounded, and text that is not a number', () => {
    const shape = { type: 'SINGLE_SELECT', valueType: 'INTEGER' } as const
    expect(checkParameterValue(shape, Number.MAX_SAFE_INTEGER)).toBeNull()
    expect(checkParameterValue(shape, parseTypedScalar('9007199254740993', 'INTEGER'))).toContain('超出支持的整数范围')
    expect(checkParameterValue(shape, parseTypedScalar('1.5', 'INTEGER'))).toContain('不是整数')
    expect(checkParameterValue({ type: 'SINGLE_SELECT', valueType: 'DECIMAL' }, parseTypedScalar('1.5', 'DECIMAL'))).toBeNull()
    expect(checkParameterValue({ type: 'SINGLE_SELECT', valueType: 'DECIMAL' }, 'abc')).toContain('不是数字')
    expect(checkParameterValue({ type: 'SINGLE_SELECT', valueType: 'BOOLEAN' }, false)).toBeNull()
  })

  it.each(['1.50', '1e2', '0.1', '12345678901234.12', '-0.00', '1.'])('takes DECIMAL %s, whose value does not change', (raw) => {
    const value = parseTypedScalar(raw, 'DECIMAL')
    expect(value).toBe(Number(raw) || 0)
    expect(checkParameterValue({ type: 'SINGLE_SELECT', valueType: 'DECIMAL' }, value)).toBeNull()
  })

  it('DECIMAL: takes a typed 1e20, but not the same number read from JSON, which may have been rounded', () => {
    const single = { type: 'SINGLE_SELECT', valueType: 'DECIMAL' } as const
    const multi = { type: 'MULTI_SELECT', valueType: 'DECIMAL' } as const
    const typed = parseTypedScalar('1e20', 'DECIMAL')
    expect(parseTypedScalar('100000000000000000000', 'DECIMAL')).toBe(typed)
    expect(checkParameterValue(single, typed)).toBeNull()
    expect(checkParameterValue(multi, [1.5, typed as string])).toBeNull()
    expect(toRequestValue(single, typed)).toBe(1e20)
    expect(toRequestValue(multi, [1.5, typed as string])).toEqual([1.5, 1e20])

    const candidate = JSON.parse('9007199254740993') as number
    for (const bad of [candidate, -candidate, 1e20]) {
      expect(checkParameterValue(single, bad)).toContain('可能已被舍入')
      expect(checkParameterValue(multi, [1.5, bad])).toContain('±9007199254740991')
    }
    expect(checkParameterValue(single, Number.MAX_SAFE_INTEGER)).toBeNull()
    expect(checkParameterValue(single, 12345678901234.12)).toBeNull()
  })

  it('toRequestValue leaves text of other types alone', () => {
    expect(toRequestValue({ type: 'SINGLE_SELECT', valueType: 'STRING' }, '100')).toBe('100')
    expect(toRequestValue({ type: 'SINGLE_SELECT' }, '100')).toBe('100')
    expect(toRequestValue({ type: 'MONTH' }, '2026-06')).toBe('2026-06')
    expect(toRequestValue({ type: 'SINGLE_SELECT', valueType: 'DECIMAL' }, null)).toBeNull()
  })

  it.each([
    ['12345678901234567891.12', '请减少位数'],
    ['0.12345678901234567891', '请减少位数'],
    ['1e999', '整数不能超出 ±9007199254740991'],
  ])('refuses DECIMAL %s instead of rounding it', (raw, advice) => {
    const value = parseTypedScalar(raw, 'DECIMAL')
    expect(value).toBe(raw)
    const message = `“${raw}”超出能准确处理的范围，${advice}`
    expect(checkParameterValue({ type: 'SINGLE_SELECT', valueType: 'DECIMAL' }, value)).toBe(message)
    expect(checkParameterValue({ type: 'MULTI_SELECT', valueType: 'DECIMAL' }, [1.5, value])).toBe(message)
  })

  it('checks date ranges and months', () => {
    const range = { type: 'DATE_RANGE' } as const
    expect(checkParameterValue(range, ['2026-06-01', null])).toBeNull()
    expect(checkParameterValue(range, ['0001-01-01', '9999-12-31'])).toBeNull()
    expect(checkParameterValue(range, ['2026-06-02', '2026-06-01'])).toBe('开始日期不能晚于结束日期')
    expect(checkParameterValue(range, ['2026-02-30', null])).toContain('有效的日期')
    expect(checkParameterValue(range, ['0000-01-01', null])).toContain('有效的日期')
    expect(checkParameterValue({ type: 'MONTH' }, '2026-06')).toBeNull()
    expect(checkParameterValue({ type: 'MONTH' }, '2026-13')).toContain('有效的月份')
    expect(checkParameterValue({ type: 'MONTH' }, '0000-01')).toContain('有效的月份')
  })
})

it('formatParameterValue', () => {
  expect(formatParameterValue(null)).toBe('')
  expect(formatParameterValue('2026-06')).toBe('2026-06')
  expect(formatParameterValue(['2026-06-01', '2026-06-30'])).toBe('2026-06-01 ~ 2026-06-30')
  expect(formatParameterValue(['2026-06-01', '2026-06-01'])).toBe('2026-06-01')
  expect(formatParameterValue(['华东', '华北'])).toBe('华东、华北')
})

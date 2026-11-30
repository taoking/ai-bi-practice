import { describe, expect, it } from 'vitest'
import { ApiError, fieldErrorMap, isAbortError, isApiError, isErrorBody } from '../errors'

describe('ApiError', () => {
  it('defaults fieldErrors to an empty list', () => {
    const err = new ApiError(403, { code: 'FORBIDDEN', message: '无权限', requestId: 'r' })
    expect(err).toBeInstanceOf(Error)
    expect(err.message).toBe('无权限')
    expect(err.fieldErrors).toEqual([])
    expect(isApiError(err)).toBe(true)
    expect(isApiError(new Error('x'))).toBe(false)
  })
})

describe('isErrorBody', () => {
  it.each([
    [{ code: 'FORBIDDEN', message: 'm', requestId: 'r' }, true],
    [{ code: 'FORBIDDEN', message: 'm' }, true],
    [{ code: '', message: 'm' }, false],
    [{ code: 'FORBIDDEN' }, false],
    [{ code: 1, message: 'm' }, false],
    [{ code: 'X', message: 'm', fieldErrors: 'no' }, false],
    [null, false],
    ['text', false],
  ])('%j -> %s', (value, expected) => {
    expect(isErrorBody(value)).toBe(expected)
  })
})

describe('isAbortError', () => {
  it('recognises DOMException AbortError only', () => {
    expect(isAbortError(new DOMException('x', 'AbortError'))).toBe(true)
    expect(isAbortError(new TypeError('x'))).toBe(false)
    expect(isAbortError(null)).toBe(false)
  })
})

describe('fieldErrorMap', () => {
  it('keys messages by JSON path and joins duplicates', () => {
    expect(
      fieldErrorMap([
        { field: 'name', code: 'REQUIRED', message: '必填' },
        { field: 'filters[0].values', code: 'SIZE', message: '太多' },
        { field: 'name', code: 'SIZE', message: '太长' },
      ]),
    ).toEqual({ name: '必填；太长', 'filters[0].values': '太多' })
  })
})

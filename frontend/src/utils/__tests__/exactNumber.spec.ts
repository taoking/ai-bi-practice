import { describe, expect, it } from 'vitest'
import { inexactNumberMessage, isNumericLiteral, isUnsafeInteger, parseExactNumber } from '../exactNumber'

describe('parseExactNumber', () => {
  it.each<[string, number]>([
    ['1.50', 1.5],
    ['1e2', 100],
    ['1E+2', 100],
    ['100e-2', 1],
    ['0.1', 0.1],
    [' +007.250 ', 7.25],
    ['.5', 0.5],
    ['1.', 1],
    ['-0.00', 0],
    ['0e5', 0],
    ['1200', 1200],
    ['0.0000001', 1e-7],
    ['1e21', 1e21],
    ['100000000000000000000', 1e20],
    ['12345678901234.12', 12345678901234.12],
    ['-9007199254740991', -9007199254740991],
  ])('%s keeps its value', (raw, expected) => {
    expect(parseExactNumber(raw)).toBe(expected)
  })

  it.each(['12345678901234567891.12', '9007199254740993', '0.12345678901234567891', '-1.00000000000000000001', '1e999', '1e-999'])(
    '%s would change',
    (raw) => {
      expect(parseExactNumber(raw)).toBeNull()
      expect(isNumericLiteral(raw)).toBe(true)
    },
  )

  it.each(['', ' ', '.', 'abc', '1.2.3', '12x', 'e5', '0x10', 'Infinity', 'NaN'])('%s is not a number', (raw) => {
    expect(parseExactNumber(raw)).toBeNull()
    expect(isNumericLiteral(raw)).toBe(false)
  })
})

it('isUnsafeInteger', () => {
  expect([9007199254740992, -9007199254740992, 1e300].every(isUnsafeInteger)).toBe(true)
  expect([Number.MAX_SAFE_INTEGER, 0, 0.5, 12345678901234.12, '9007199254740993', null].some(isUnsafeInteger)).toBe(false)
})

it.each([
  ['1e20', '整数不能超出 ±9007199254740991'],
  ['-9007199254740993.0', '整数不能超出 ±9007199254740991'],
  [1e20, '整数不能超出 ±9007199254740991'],
  ['12345678901234567891.12', '请减少位数'],
  ['0.12345678901234567891', '请减少位数'],
])('inexactNumberMessage(%s) says what the limit is', (value, advice) => {
  expect(inexactNumberMessage(value)).toBe(`“${value}”超出能准确处理的范围，${advice}`)
})

// Typed numbers and JavaScript's double precision: a number is only usable when it is sent as the value
// that was typed. Compared as decimal values, so `1.50` and `1e2` are fine and `12345678901234567891.12` is not.

const NUMERIC_LITERAL = /^([+-]?)(\d+\.?\d*|\.\d+)(?:e([+-]?\d+))?$/i

/** Sign, digits without outer zeros, and power of ten; equal for equal decimal values. `null`: not a number. */
function canonicalDecimal(raw: string): string | null {
  const m = NUMERIC_LITERAL.exec(raw.trim())
  if (!m) return null
  const [intPart, fraction = ''] = m[2].split('.')
  const digits = (intPart + fraction).replace(/^0+/, '')
  if (digits === '') return '0'
  const significant = digits.replace(/0+$/, '')
  const exponent = Number(m[3] ?? 0) - fraction.length + (digits.length - significant.length)
  return `${m[1] === '-' ? '-' : ''}${significant}e${exponent}`
}

/** Significant digits and decimal places of a number, both without zeros at the end; `null`: not a number. */
export function decimalShape(raw: string): { digits: number; decimals: number } | null {
  const canonical = canonicalDecimal(raw)
  if (canonical === null) return null
  const [digits, exponent = '0'] = canonical.replace(/^-/, '').split('e')
  return { digits: digits.length, decimals: Math.max(0, -Number(exponent)) }
}

export function isNumericLiteral(raw: string): boolean {
  return canonicalDecimal(raw) !== null
}

/** The number `raw` stands for; `null` when it is not a number or JavaScript would change its value. */
export function parseExactNumber(raw: string): number | null {
  const typed = canonicalDecimal(raw)
  if (typed === null) return null
  const n = Number(raw.trim())
  // `String(n)` is also what JSON.stringify writes.
  if (!Number.isFinite(n) || canonicalDecimal(String(n)) !== typed) return null
  return n === 0 ? 0 : n // no -0
}

/** An integer that may already have been rounded when it was read from JSON. */
export function isUnsafeInteger(value: unknown): boolean {
  return typeof value === 'number' && Number.isInteger(value) && !Number.isSafeInteger(value)
}

function isIntegerLiteral(raw: string): boolean {
  const canonical = canonicalDecimal(raw)
  return canonical !== null && !/e-/.test(canonical)
}

/** Why a number is refused: an integer has a fixed limit, anything else has too many digits. */
export function inexactNumberMessage(value: unknown): string {
  const raw = String(value)
  const advice = isIntegerLiteral(raw) ? `整数不能超出 ±${Number.MAX_SAFE_INTEGER}` : '请减少位数'
  return `“${raw}”超出能准确处理的范围，${advice}`
}

// Front-end checks for user forms, same rules as the backend (PRD US-05, §2.8; openapi.yaml
// `Username`, `Name`, `Password`). Only for feedback: the backend checks again and its
// `fieldErrors` win (PRD §2.12).

export const USERNAME_PATTERN = /^[A-Za-z0-9_.-]{3,32}$/
export const USERNAME_MAX = 32
export const DISPLAY_NAME_MAX = 64
export const PASSWORD_MIN = 8
export const PASSWORD_MAX = 64
/** BCrypt only uses the first 72 bytes. */
export const PASSWORD_MAX_BYTES = 72

/** UTF-8 length; a lone surrogate counts as 3 bytes, like TextEncoder's U+FFFD. */
export function utf8ByteLength(s: string): number {
  let bytes = 0
  for (const ch of s) {
    const cp = ch.codePointAt(0) ?? 0
    bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4
  }
  return bytes
}

/** Characters as code points, so an emoji counts once (JSON Schema `maxLength`). */
function charCount(s: string): number {
  return [...s].length
}

/** Error message, or null when valid. */
export function checkUsername(value: string): string | null {
  if (value === '') return '请输入用户名'
  if (!USERNAME_PATTERN.test(value)) return '用户名为 3～32 位，只能包含字母、数字、_、.、-'
  return null
}

export function checkDisplayName(value: string): string | null {
  const trimmed = value.trim()
  if (trimmed === '') return '请输入显示名'
  if (charCount(trimmed) > DISPLAY_NAME_MAX) return `显示名不超过 ${DISPLAY_NAME_MAX} 个字符`
  return null
}

export function checkPassword(value: string): string | null {
  if (value === '') return '请输入密码'
  const n = charCount(value)
  if (n < PASSWORD_MIN || n > PASSWORD_MAX) return `密码为 ${PASSWORD_MIN}～${PASSWORD_MAX} 个字符`
  if (utf8ByteLength(value) > PASSWORD_MAX_BYTES) return `密码过长：UTF-8 编码后不能超过 ${PASSWORD_MAX_BYTES} 字节`
  if (!/[A-Za-z]/.test(value) || !/[0-9]/.test(value)) return '密码至少包含一个英文字母和一个数字'
  return null
}

/** Wraps a check as an el-form validator. */
export function formValidator(check: (value: string) => string | null) {
  return (_rule: unknown, value: unknown, callback: (error?: Error) => void): void => {
    const message = check(typeof value === 'string' ? value : '')
    callback(message === null ? undefined : new Error(message))
  }
}

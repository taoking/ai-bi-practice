// Front-end checks for the datasource form, same rules as the backend (PRD US-10, §2.8;
// openapi.yaml `Name`, `Host`, `DbIdentifier`, `Timezone`, `Description`, `password`).
// Only for feedback: the backend checks again and its `fieldErrors` win (PRD §2.12).

export const NAME_MAX = 64
export const HOST_PATTERN = /^[A-Za-z0-9.-]{1,253}$/
export const HOST_MAX = 253
export const DB_IDENTIFIER_PATTERN = /^[A-Za-z0-9_$-]{1,64}$/
export const DB_IDENTIFIER_MAX = 64
export const PORT_MIN = 1
export const PORT_MAX = 65535
export const PASSWORD_MAX = 256
export const TIMEZONE_MAX = 64
export const DESCRIPTION_MAX = 500

/** Characters as code points, so an emoji counts once (JSON Schema `maxLength`). */
export function charCount(s: string): number {
  return [...s].length
}

/** Error message, or null when valid. */
export function checkName(value: string): string | null {
  const trimmed = value.trim()
  if (trimmed === '') return '请输入名称'
  if (charCount(trimmed) > NAME_MAX) return `名称不超过 ${NAME_MAX} 个字符`
  return null
}

export function checkHost(value: string): string | null {
  if (value === '') return '请输入主机'
  if (!HOST_PATTERN.test(value)) return '主机只能是主机名或 IPv4，只能包含字母、数字、.、-'
  return null
}

export function checkPort(value: number | null | undefined): string | null {
  if (value === null || value === undefined) return '请输入端口'
  if (!Number.isInteger(value) || value < PORT_MIN || value > PORT_MAX) return `端口为 ${PORT_MIN}～${PORT_MAX} 的整数`
  return null
}

function checkDbIdentifier(value: string, label: string): string | null {
  if (value === '') return `请输入${label}`
  if (!DB_IDENTIFIER_PATTERN.test(value)) return `${label}为 1～64 位，只能包含字母、数字、_、-、$`
  return null
}

export function checkDatabase(value: string): string | null {
  return checkDbIdentifier(value, '数据库名')
}

export function checkUsername(value: string): string | null {
  return checkDbIdentifier(value, '用户名')
}

/**
 * When the password may be left empty (PRD US-10, US-11):
 * - `required`: creating, so there is no stored password to fall back on;
 * - `reentry`: editing, but type, host, port, database or username differs from the stored
 *   value, so the stored password must not be sent to the new target (#73);
 * - `optional`: editing the same target; empty keeps the stored password.
 */
export type PasswordRule = 'required' | 'reentry' | 'optional'

export const PASSWORD_REENTRY_MESSAGE = '连接目标已改变，请重新输入密码'

export function checkPassword(value: string, rule: PasswordRule): string | null {
  if (value === '') {
    if (rule === 'required') return '请输入密码'
    if (rule === 'reentry') return PASSWORD_REENTRY_MESSAGE
    return null
  }
  if (charCount(value) > PASSWORD_MAX) return `密码不超过 ${PASSWORD_MAX} 个字符`
  return null
}

/** Only the length: whether the backend (Java ZoneId) knows the name is its call. */
export function checkTimezone(value: string): string | null {
  if (value.trim() === '') return '请选择时区'
  if (charCount(value) > TIMEZONE_MAX) return `时区不超过 ${TIMEZONE_MAX} 个字符`
  return null
}

export function checkDescription(value: string): string | null {
  if (charCount(value) > DESCRIPTION_MAX) return `描述不超过 ${DESCRIPTION_MAX} 个字符`
  return null
}

/** Wraps a check as an el-form validator. */
export function formValidator<V>(check: (value: V) => string | null) {
  return (_rule: unknown, value: V, callback: (error?: Error) => void): void => {
    const message = check(value)
    callback(message === null ? undefined : new Error(message))
  }
}

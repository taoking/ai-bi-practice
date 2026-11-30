// Validates the `redirect` query parameter of the login page (PRD §2.1, 架构 §3.2).

export const DEFAULT_REDIRECT = '/'

/**
 * Returns `value` when it is an in-app path, otherwise `/`.
 *
 * Accepted: a string starting with `/`, not `//`, without `\` (browsers read `/\evil.com`
 * as `//evil.com`). Control characters are rejected too: browsers drop tab / newline
 * from URLs, so `/<TAB>/evil.com` would become `//evil.com`.
 * Anything else (absolute URLs, `//host`, arrays from a repeated query key, missing) → `/`.
 */
export function safeRedirect(value: unknown): string {
  if (typeof value !== 'string') return DEFAULT_REDIRECT
  if (!value.startsWith('/') || value.startsWith('//')) return DEFAULT_REDIRECT
  if (value.includes('\\')) return DEFAULT_REDIRECT
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f]/.test(value)) return DEFAULT_REDIRECT
  return value
}

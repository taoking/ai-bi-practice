import { describe, expect, it } from 'vitest'
import { DEFAULT_REDIRECT, safeRedirect } from '../redirect'

describe('safeRedirect (PRD §2.1)', () => {
  it.each(['/', '/charts/7', '/charts/7?mode=edit#top', '/dashboards/1?f=a%2Fb'])(
    'keeps in-app path %s',
    (path) => {
      expect(safeRedirect(path)).toBe(path)
    },
  )

  it('sends //evil.com (protocol-relative URL) home', () => {
    expect(safeRedirect('//evil.com')).toBe(DEFAULT_REDIRECT)
  })

  it('sends /\\evil.com (browsers read it as //evil.com) home', () => {
    expect(safeRedirect('/\\evil.com')).toBe(DEFAULT_REDIRECT)
  })

  it.each([
    ['absolute URL', 'https://evil.com/'],
    ['scheme', 'javascript:alert(1)'],
    ['relative path', 'charts/7'],
    ['empty string', ''],
    ['backslash later in the path', '/charts\\..\\evil'],
    ['tab that browsers strip into //', '/\t/evil.com'],
    ['newline', '/\n/evil.com'],
    ['triple slash', '///evil.com'],
  ])('sends %s home', (_name, value) => {
    expect(safeRedirect(value)).toBe(DEFAULT_REDIRECT)
  })

  it.each([
    ['undefined', undefined],
    ['null', null],
    ['array from a repeated query key', ['/charts/1', '/charts/2']],
    ['number', 7],
  ])('sends %s home', (_name, value) => {
    expect(safeRedirect(value)).toBe(DEFAULT_REDIRECT)
  })
})

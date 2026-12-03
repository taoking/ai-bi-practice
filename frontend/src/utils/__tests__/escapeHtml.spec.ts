import { describe, expect, it } from 'vitest'
import { escapeHtml } from '../escapeHtml'

describe('escapeHtml', () => {
  it('escapes the five HTML special characters', () => {
    expect(escapeHtml(`<img src=x onerror="alert('1')">&`)).toBe(
      '&lt;img src=x onerror=&quot;alert(&#39;1&#39;)&quot;&gt;&amp;',
    )
  })

  it('escapes existing entities again, so they show as text', () => {
    expect(escapeHtml('&lt;')).toBe('&amp;lt;')
  })

  it('leaves plain text, including Chinese and % _, unchanged', () => {
    expect(escapeHtml('华东 50%_a')).toBe('华东 50%_a')
  })

  it('turns null and undefined into an empty string, other scalars into text', () => {
    expect(escapeHtml(null)).toBe('')
    expect(escapeHtml(undefined)).toBe('')
    expect(escapeHtml(12.5)).toBe('12.5')
    expect(escapeHtml(false)).toBe('false')
  })
})

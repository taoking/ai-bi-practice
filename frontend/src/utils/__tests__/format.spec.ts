import { describe, expect, it } from 'vitest'
import { formatDateTime } from '../format'

describe('formatDateTime', () => {
  it('shows an API timestamp as local YYYY-MM-DD HH:mm', () => {
    const iso = '2026-11-30T08:05:00Z'
    const d = new Date(iso)
    const pad = (n: number) => String(n).padStart(2, '0')
    expect(formatDateTime(iso)).toBe(
      `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`,
    )
    expect(formatDateTime('2026-11-30T09:12:30.123Z')).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/)
  })

  it('returns unparsable input unchanged', () => {
    expect(formatDateTime('not a date')).toBe('not a date')
  })
})

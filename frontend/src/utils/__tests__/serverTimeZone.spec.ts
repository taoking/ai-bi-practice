import { describe, expect, it } from 'vitest'
import { calendarDay, isKnownTimeZone } from '../serverTimeZone'

function dayOf(timeZone: string, instant: string): string {
  const { year, month, day } = calendarDay(timeZone, new Date(instant))
  return `${year}-${String(month).padStart(2, '0')}-${String(day).padStart(2, '0')}`
}

describe('calendarDay', () => {
  it.each([
    ['Asia/Shanghai', '2026-06-30T17:00:00Z', '2026-07-01'],
    ['UTC', '2026-06-30T17:00:00Z', '2026-06-30'],
    ['UTC', '2026-01-01T00:00:00Z', '2026-01-01'],
    ['Pacific/Kiritimati', '2026-06-30T10:30:00Z', '2026-07-01'],
    ['Pacific/Pago_Pago', '2026-06-30T10:30:00Z', '2026-06-29'],
    ['Etc/GMT-8', '2026-12-31T16:00:00Z', '2027-01-01'],
  ])('%s at %s is %s', (timeZone, instant, expected) => {
    expect(dayOf(timeZone, instant)).toBe(expected)
  })

  // The table in 架构 §2.8.6: midnight before and after both DST changes.
  it.each([
    ['2026-03-08T04:59:59Z', '2026-03-07'],
    ['2026-03-08T05:00:00Z', '2026-03-08'],
    ['2026-03-09T03:59:59Z', '2026-03-08'],
    ['2026-03-09T04:00:00Z', '2026-03-09'],
    ['2026-11-01T03:59:59Z', '2026-10-31'],
    ['2026-11-01T04:00:00Z', '2026-11-01'],
    ['2026-11-02T04:59:59Z', '2026-11-01'],
    ['2026-11-02T05:00:00Z', '2026-11-02'],
  ])('America/New_York at %s is %s', (instant, expected) => {
    expect(dayOf('America/New_York', instant)).toBe(expected)
  })

  it('falls back to UTC for a zone the browser does not know', () => {
    expect(isKnownTimeZone('Asia/Shanghai')).toBe(true)
    for (const unknown of ['Mars/Olympus', '']) {
      expect(isKnownTimeZone(unknown)).toBe(false)
      expect(dayOf(unknown, '2026-06-30T17:00:00Z')).toBe('2026-06-30')
    }
  })
})

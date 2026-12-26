// "Today" in the server's time zone (架构 §2.8.6, §3.7), so that prefilled relative dates match the backend's
// whatever the browser's own zone is.

/** Used when the backend sends no zone (older versions count in UTC) or the browser does not know it. */
export const FALLBACK_TIME_ZONE = 'UTC'

/** A calendar day; `month` is 1～12. */
export interface CalendarDay {
  year: number
  month: number
  day: number
}

function dayFormat(timeZone: string): Intl.DateTimeFormat {
  return new Intl.DateTimeFormat('en-US-u-ca-gregory-nu-latn', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  })
}

/** False when `Intl` rejects the name, i.e. an old browser and a newer zone. */
export function isKnownTimeZone(timeZone: string): boolean {
  try {
    dayFormat(timeZone)
    return true
  } catch (e) {
    if (e instanceof RangeError) return false
    throw e
  }
}

/** The date of `now` in `timeZone`; in UTC when the browser does not know the zone. */
export function calendarDay(timeZone: string, now: Date): CalendarDay {
  const parts = dayFormat(isKnownTimeZone(timeZone) ? timeZone : FALLBACK_TIME_ZONE).formatToParts(now)
  const valueOf = (type: 'year' | 'month' | 'day') => Number(parts.find((p) => p.type === type)?.value)
  return { year: valueOf('year'), month: valueOf('month'), day: valueOf('day') }
}

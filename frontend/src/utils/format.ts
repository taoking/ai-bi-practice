// Display formats (架构 §3.1).

function pad(n: number): string {
  return String(n).padStart(2, '0')
}

/** API timestamp (ISO 8601, UTC) → `YYYY-MM-DD HH:mm` in the browser's time zone. Unparsable input is returned as is. */
export function formatDateTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

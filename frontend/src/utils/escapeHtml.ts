// Escaping for text that ends up in HTML outside Vue templates, e.g. ECharts tooltip and label
// formatters (架构 §3.5, PRD §2.10). Values come from user databases: always escape them.

const ENTITIES: Record<string, string> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
}

/** Escapes `& < > " '`. `null` / `undefined` become an empty string; other values use `String()`. */
export function escapeHtml(value: string | number | boolean | null | undefined): string {
  if (value === null || value === undefined) return ''
  return String(value).replace(/[&<>"']/g, (c) => ENTITIES[c])
}

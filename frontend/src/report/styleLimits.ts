// Limits and defaults of widths and number formats (openapi.yaml `ReportColumnWidth`, `ReportNumberFormat`).
// Apart from styleOps.ts so that compatibility.ts, format.ts and gridModel.ts can use them without an import cycle.
export const MIN_COLUMN_WIDTH = 40
export const MAX_COLUMN_WIDTH = 800
export const MAX_NUMBER_DECIMALS = 8
export const DEFAULT_DECIMAL_PLACES = 2
export const DEFAULT_PERCENT_PLACES = 1

export const MIN_FONT_SIZE = 6
export const MAX_FONT_SIZE = 72
export const BORDER_SIDES = ['top', 'right', 'bottom', 'left'] as const
export const BORDER_WIDTHS = { THIN: 1, MEDIUM: 2, THICK: 3 } as const

export function isReportColor(value: unknown): value is string {
  return typeof value === 'string' && /^#[0-9A-Fa-f]{6}$/.test(value)
}

export function isFontSize(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value >= MIN_FONT_SIZE && value <= MAX_FONT_SIZE
}

export function isBorderStyle(value: unknown): value is keyof typeof BORDER_WIDTHS {
  return typeof value === 'string' && Object.hasOwn(BORDER_WIDTHS, value)
}

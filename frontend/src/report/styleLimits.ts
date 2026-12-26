// Limits and defaults of widths and number formats (openapi.yaml `ReportColumnWidth`, `ReportNumberFormat`).
// Apart from styleOps.ts so that compatibility.ts, format.ts and gridModel.ts can use them without an import cycle.
export const MIN_COLUMN_WIDTH = 40
export const MAX_COLUMN_WIDTH = 800
export const MAX_NUMBER_DECIMALS = 8
export const DEFAULT_DECIMAL_PLACES = 2
export const DEFAULT_PERCENT_PLACES = 1

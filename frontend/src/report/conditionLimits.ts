// Limits of conditional formats (openapi.yaml `ReportCell.conditions`, `ReportCondition.values`).
import type { ReportCell } from '../api/types'

export const MAX_CELL_CONDITIONS = 5
export const MAX_TEMPLATE_CONDITIONS = 500
export const MAX_CONDITION_DECIMALS = 8
/** Of numbers with decimals; integers only have to be safe ones. */
export const MAX_CONDITION_DIGITS = 15
export const MAX_CONDITION_TEXT_LENGTH = 1000

export function totalConditions(cells: readonly ReportCell[]): number {
  return cells.reduce((sum, cell) => sum + (cell.conditions?.length ?? 0), 0)
}

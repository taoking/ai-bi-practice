// Clicking a chart to filter the others (US-64, CR-006), shared by the chart type modules: which
// result columns and values can become a condition, and how two selections compare. Values always
// come from the query result, never from the text on screen.
import type { CellValue, CrossFilterSelection, Dimension, ResultColumn } from '../api/types'
import { MAX_STRING_VALUE_LENGTH } from '../spec/rules'

/** A place in a drawn chart: a mark of an ECharts series, or a table cell. */
export type ChartPoint =
  | { kind: 'mark'; seriesIndex: number; dataIndex: number }
  /** `row` is the index in the result's rows, whatever the table's sorting and page. */
  | { kind: 'cell'; row: number; columnKey: string }

/** What clicking the points of one drawn result selects. */
export interface ChartPicker {
  /** The conditions a point stands for (1 or 2, ANDed); `null` when it cannot be clicked. */
  pick(point: ChartPoint): CrossFilterSelection[] | null
  /** Every point of the chart that may be clickable. */
  points(): Iterable<ChartPoint>
}

type FieldColumn = ResultColumn & { fieldId: number }

/**
 * Whether a column can be a condition. Not decimals (JSON numbers lose digits) nor date-times
 * without a grain (fractions of a second are cut off): "equals" could match no row at all.
 */
function isClickableColumn(column: ResultColumn): column is FieldColumn {
  if (column.kind !== 'DIMENSION' && column.kind !== 'SERIES') return false
  if (column.fieldId == null) return false
  switch (column.dataType) {
    case 'DECIMAL':
    case 'UNKNOWN':
      return false
    case 'DATETIME':
      // The backend sends `null`, not a missing key, for "no grain".
      return Boolean(column.timeGrain)
    default:
      return true
  }
}

function isClickableValue(value: CellValue): boolean {
  if (typeof value === 'number') return Number.isSafeInteger(value)
  if (typeof value === 'string') return value.length <= MAX_STRING_VALUE_LENGTH
  return true
}

/** Field and grain as the contract writes them: no `timeGrain` key when there is none. */
function toDimension(column: FieldColumn): Dimension {
  return { fieldId: column.fieldId, ...(column.timeGrain ? { timeGrain: column.timeGrain } : {}) }
}

/** The fields the columns of a result offer as conditions, in column order. */
export function clickableFields(columns: readonly ResultColumn[]): Dimension[] {
  return columns.filter(isClickableColumn).map(toDimension)
}

/**
 * The conditions for the cells a point stands for. Columns that cannot be conditions are left out;
 * `null` when none is left, or when a remaining value cannot be sent back exactly.
 */
export function toSelections(cells: readonly { column: ResultColumn; value: CellValue }[]): CrossFilterSelection[] | null {
  const selections: CrossFilterSelection[] = []
  for (const { column, value } of cells) {
    if (!isClickableColumn(column)) continue
    if (!isClickableValue(value)) return null
    selections.push({ ...toDimension(column), value })
  }
  return selections.length > 0 ? selections : null
}

/** Same conditions, in any order (swapping X axis and series changes nothing). */
export function sameSelections(a: readonly CrossFilterSelection[], b: readonly CrossFilterSelection[]): boolean {
  return (
    a.length === b.length &&
    a.every((x) => b.some((y) => x.fieldId === y.fieldId && x.timeGrain === y.timeGrain && x.value === y.value))
  )
}

/**
 * Whether a point is part of `selections`; `null` when no point of the chart is, so that nothing
 * is highlighted (another chart may have filtered the selected value away).
 */
export function selectedPoints(
  picker: ChartPicker,
  selections: readonly CrossFilterSelection[],
): ((point: ChartPoint) => boolean) | null {
  const isSelected = (point: ChartPoint): boolean => {
    const picked = picker.pick(point)
    return picked !== null && sameSelections(picked, selections)
  }
  for (const point of picker.points()) if (isSelected(point)) return isSelected
  return null
}

/** Opacity of what is not selected while something is. */
export const DIMMED_OPACITY = 0.3

/** Data item options of a bar or slice that is not selected. Its label would fade with it. */
export const DIMMED_ITEM = { itemStyle: { opacity: DIMMED_OPACITY }, label: { opacity: 1 } }

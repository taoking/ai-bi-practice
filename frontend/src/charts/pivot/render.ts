// Pivot spec + query result → pivot layout (US-53, openapi.yaml `QueryResult`, `PivotTotals`).
// Pure (架构 §3.5): cells stay raw; the component formats them, pages the rows and merges headers.
// - The column list and its order come from the column totals level, which is always there and
//   complete; without column dimensions there is one combination, holding the measures.
// - Every level is matched to rows and columns by its dimension values. JSON can turn two groups
//   into the same value (integers beyond 2^53, long decimals, special values shown as null); then
//   the table is refused rather than letting one overwrite the other.
import type { CellValue, PivotChartSpec, PivotOptions, PivotTotals, QueryResult, ResultColumn } from '../../api/types'
import { columnLabel } from '../../utils/format'
import type { ChartRenderOutput, PivotCell, PivotLine, PivotOutput, PivotRow, PivotSubtotal } from '../types'

export const PIVOT_DEFAULTS: Required<PivotOptions> = {
  showRowTotals: true,
  showColumnTotals: true,
  showGrandTotal: true,
  showSubtotals: true,
  pageSize: 20,
}

export const AMBIGUOUS_GROUPS = '有多个分组显示为同一个值，无法画成透视表'
export const LIMIT_TOO_SMALL = '行数上限太小，一行都没有取全，请调大“只显示前 N 条”'

class AmbiguousGroupsError extends Error {}

type Row = readonly CellValue[]

/** One row group of a level: the measures at each column combination it has. */
interface Group {
  keys: Row
  cells: Map<number, Row>
}

const keyOf = (values: Row): string => JSON.stringify(values)

function columnsOfKind(result: QueryResult, kind: ResultColumn['kind']): ResultColumn[] {
  return result.columns.filter((c) => c.kind === kind).map((c) => ({ ...c, label: columnLabel(c) }))
}

export function renderPivot(spec: PivotChartSpec, result: QueryResult): ChartRenderOutput {
  // The container shows "没有数据" itself; only a result cut down to nothing gets here.
  if (result.rows.length === 0) return { kind: 'error', message: result.truncated ? LIMIT_TOO_SMALL : '没有数据' }
  try {
    return layOut(spec, result)
  } catch (e) {
    if (e instanceof AmbiguousGroupsError) return { kind: 'error', message: AMBIGUOUS_GROUPS }
    throw e
  }
}

function layOut(spec: PivotChartSpec, result: QueryResult): PivotOutput {
  const options = { ...PIVOT_DEFAULTS, ...spec.options }
  const rowDimensions = columnsOfKind(result, 'DIMENSION')
  const columnDimensions = columnsOfKind(result, 'SERIES')
  const measures = columnsOfKind(result, 'MEASURE')
  const depth = rowDimensions.length
  const width = columnDimensions.length
  const split = width > 0

  const levelOf = (rowDimensionCount: number, bySeries: boolean): PivotTotals | undefined =>
    result.totals?.find((t) => t.rowDimensionCount === rowDimensionCount && t.bySeries === bySeries)

  const columnTotalsLevel = levelOf(0, split)
  if (split && !columnTotalsLevel) throw new Error('pivot result has no column totals')
  const columns: Row[] = split ? (columnTotalsLevel?.rows ?? []).map((row) => row.slice(0, width)) : [[]]
  const columnIndex = new Map(columns.map((values, i) => [keyOf(values), i]))
  if (columnIndex.size < columns.length) throw new AmbiguousGroupsError()

  /** The row groups of a level, in order. */
  function groupsOf(rows: readonly Row[], rowCount: number, bySeries: boolean): Map<string, Group> {
    const groups = new Map<string, Group>()
    let last: Group | undefined
    for (const row of rows) {
      const keys = row.slice(0, rowCount)
      const at = rowCount + (bySeries ? width : 0)
      const column = columnIndex.get(keyOf(bySeries ? row.slice(rowCount, at) : columns[0]))
      if (column === undefined) throw new Error('pivot cell in an unknown column')
      const key = keyOf(keys)
      let group = groups.get(key)
      if (!group) {
        group = { keys, cells: new Map() }
        groups.set(key, group)
      } else if (group !== last || group.cells.has(column)) {
        // Rows are sorted by group: one that comes back is another group with the same value.
        throw new AmbiguousGroupsError()
      }
      // Without `bySeries` the only cell of a group is filed under column 0.
      group.cells.set(column, row.slice(at))
      last = group
    }
    return groups
  }

  function groupsOfLevel(rowCount: number, bySeries: boolean): Map<string, Group> | null {
    const level = levelOf(rowCount, bySeries)
    return level ? groupsOf(level.rows, rowCount, bySeries) : null
  }

  /** The total of each row group; `null` when there are no row totals for the level. */
  const rowTotalsOf = (rowCount: number) => (split ? groupsOfLevel(rowCount, false) : null)
  const totalIn = (totals: Map<string, Group> | null, key: string): PivotCell | null =>
    totals ? (totals.get(key)?.cells.get(0) ?? 'not-returned') : null

  const finest = [...groupsOf(result.rows, depth, split).entries()]
  const rowTotals = rowTotalsOf(depth)
  const rows: PivotRow[] = finest.map(([key, group]) => ({ ...group, total: totalIn(rowTotals, key) }))

  const subtotals: PivotSubtotal[] = []
  for (let level = 1; level < depth; level++) {
    const lines = groupsOfLevel(level, split)
    const totals = rowTotalsOf(level)
    const groups = prefixGroups(rows, level)
    if (!lines) continue
    // The backend leaves out the subtotals of groups that are not shown, and all come after the last
    // one shown: fewer rows than the limit means the cut was among those, so that group is complete.
    const source = levelOf(level, split)
    const cutInLastGroup = source?.truncated === true && source.rows.length >= result.limit
    groups.forEach(({ key, keys, lastRow, columns: shown }, i) => {
      const cells = new Map<number, PivotCell>(lines.get(key)?.cells)
      const returned = Math.max(-1, ...cells.keys())
      // Every cell shown has a subtotal; if it is missing, the level was cut off.
      for (const column of shown) if (!cells.has(column)) cells.set(column, 'not-returned')
      // Cut off within the last group: what follows is unknown, as rows of the group may be missing too.
      if (cutInLastGroup && i === groups.length - 1) {
        for (let c = returned + 1; c < columns.length; c++) cells.set(c, 'not-returned')
      }
      subtotals.push({ level, keys, lastRow, cells, total: totalIn(totals, key) })
    })
  }
  subtotals.sort((a, b) => a.lastRow - b.lastRow || b.level - a.level)

  // With column dimensions the level is always there, for the column list, even when it is not shown.
  let columnTotals: PivotLine | null = null
  if (columnTotalsLevel && options.showColumnTotals) {
    const cells = groupsOf(columnTotalsLevel.rows, 0, split).get(keyOf([]))?.cells ?? new Map<number, Row>()
    columnTotals = { cells, total: split ? (levelOf(0, false)?.rows[0] ?? null) : null }
  }

  return {
    kind: 'pivot',
    rowDimensions,
    columnDimensions,
    measures,
    columns,
    rows,
    subtotals,
    columnTotals,
    hasRowTotals: rowTotals !== null,
    pageSize: options.pageSize,
  }
}

interface PrefixGroup {
  key: string
  keys: Row
  lastRow: number
  /** The columns its rows have data in. */
  columns: Set<number>
}

/** The rows grouped by their first `level` dimensions, in order. */
function prefixGroups(rows: readonly PivotRow[], level: number): PrefixGroup[] {
  const groups = new Map<string, PrefixGroup>()
  rows.forEach((row, i) => {
    const keys = row.keys.slice(0, level)
    const key = keyOf(keys)
    let group = groups.get(key)
    if (!group) {
      group = { key, keys, lastRow: i, columns: new Set() }
      groups.set(key, group)
    } else if (group.lastRow !== i - 1) {
      throw new AmbiguousGroupsError()
    }
    group.lastRow = i
    for (const column of row.cells.keys()) group.columns.add(column)
  })
  return [...groups.values()]
}

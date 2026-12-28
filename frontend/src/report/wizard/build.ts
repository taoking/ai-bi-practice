import type { Aggregation, ReportCell, ReportCellContent, ReportDetailSort, ReportSource, ReportTemplate, TimeGrain } from '../../api/types'
import { sortCellsByPosition } from '../gridModel'

export interface Group {
  fieldId: number
  title: string
  timeGrain?: TimeGrain
}

export interface Column {
  fieldId: number
  title: string
  aggregation?: Aggregation
  share?: boolean
}

interface Base {
  source: ReportSource
  allocate: (row: number, column: number) => string
  subtotals: boolean
}

export interface GroupDetail extends Base {
  groups: Group[]
  columns: Column[]
  detailSorts?: ReportDetailSort[]
  total: boolean
}

export interface Crosstab extends Base {
  rows: Group[]
  columns: Group[]
  measures: (Column & { aggregation: Aggregation })[]
  rowTotals: boolean
  columnTotals: boolean
}

export function canShare(aggregation: Aggregation | undefined, detail: boolean): boolean {
  return aggregation === 'SUM' || (!detail && aggregation === 'COUNT')
}

const parent = (cell: ReportCell) => ({ mode: 'CELL' as const, cellId: cell.id })
const span = (rowSpan: number, columnSpan = 1) => ({
  ...(rowSpan > 1 && { rowSpan }), ...(columnSpan > 1 && { columnSpan }),
})

// Both layouts have a row of data followed by subtotals from the innermost group out.
function layout({ source, allocate }: Base, groups: Group[], headerRows: number, subtotalCount: number, total: boolean) {
  const sourceId = source.id
  const cells: ReportCell[] = []
  function put(row: number, column: number, content: ReportCellContent, props: Partial<ReportCell> = {}) {
    const cell: ReportCell = { id: allocate(row, column), row, column, content, ...props }
    cells.push(cell)
    return cell
  }
  function group({ fieldId, timeGrain }: Group): ReportCellContent {
    return { type: 'GROUP', sourceId, fieldId, direction: 'ASC', ...(timeGrain && { timeGrain }) }
  }
  const row = headerRows + 1
  const anchors = groups.map((g, i) => {
    put(1, i + 1, { type: 'TEXT', text: g.title }, span(headerRows))
    return put(row, i + 1, group(g), { expand: 'DOWN' })
  })
  const lines: { row: number; props: Partial<ReportCell> }[] = [{ row, props: {} }]
  for (let i = subtotalCount; i > 0; i--) {
    const next = row + lines.length
    put(next, i + 1, { type: 'TEXT', text: '小计' })
    lines.push({ row: next, props: { leftParent: parent(anchors[i - 1]) } })
  }
  const last = row + subtotalCount + Number(total)
  if (total) {
    put(last, 1, { type: 'TEXT', text: '总计' })
    lines.push({ row: last, props: {} })
  }
  function finish(columnCount: number): ReportTemplate {
    return { templateVersion: 1, rowCount: last, columnCount, sources: [source], cells: sortCellsByPosition(cells) }
  }
  return { put, group, lines, finish, sourceId }
}

export function buildGroupDetail(options: GroupDetail): ReportTemplate {
  const { groups, columns, detailSorts, subtotals } = options
  const summary = columns.some((c, i) => (!detailSorts || i > 0) && c.aggregation)
  const total = summary && (options.total || columns.some((c) => c.share && canShare(c.aggregation, !!detailSorts)))
  const count = summary && subtotals ? groups.length - (detailSorts ? 0 : 1) : 0
  const { put, lines, finish, sourceId } = layout(options, groups, 1, count, total)
  let col = groups.length
  columns.forEach(({ fieldId, title, aggregation, share }, index) => {
    put(1, ++col, { type: 'TEXT', text: title })
    if (detailSorts && index === 0) {
      put(2, col, { type: 'DETAIL', sourceId, fieldId, sorts: detailSorts.map((s) => ({ ...s })) }, { expand: 'DOWN' })
      return
    }
    const values: ReportCell[] = []
    for (const { row, props } of lines) {
      if (detailSorts && row === 2) values.push(put(row, col, { type: 'VALUE', sourceId, fieldId }))
      else if (aggregation) values.push(put(row, col, { type: 'AGGREGATE', sourceId, fieldId, aggregation }, props))
    }
    if (share && canShare(aggregation, !!detailSorts)) {
      put(1, ++col, { type: 'TEXT', text: title + '占比' })
      const denominator = values.pop()!
      values.forEach((value, i) => {
        put(value.row, col, { type: 'FORMULA', expression: `{${value.id}} / {${denominator.id}}` }, {
          ...lines[i].props, style: { numberFormat: { type: 'PERCENT', decimals: 1 } },
        })
      })
    }
  })
  return finish(col)
}

export function buildCrosstab(options: Crosstab): ReportTemplate {
  const { rows, columns, measures, subtotals, columnTotals, rowTotals } = options
  const width = measures.length
  const headers = columns.length + Number(width > 1)
  const { put, group, lines, finish, sourceId } = layout(options, rows, headers, subtotals ? rows.length - 1 : 0, columnTotals)
  const first = rows.length + 1
  const anchors = columns.map((g, i) => put(i + 1, first, group(g), { expand: 'RIGHT', ...span(1, width) }))
  if (rowTotals) put(1, first + width, { type: 'TEXT', text: '合计' }, span(columns.length, width))
  function metrics(start: number, repeated: boolean) {
    measures.forEach(({ fieldId, title, aggregation }, i) => {
      // AUTO only looks in the top-left column of a merged group.
      const up = repeated && i > 0 ? { upParent: parent(anchors[anchors.length - 1]) } : {}
      if (width > 1) put(headers, start + i, { type: 'TEXT', text: title }, up)
      for (const { row, props } of lines) {
        put(row, start + i, { type: 'AGGREGATE', sourceId, fieldId, aggregation }, { ...props, ...up })
      }
    })
  }
  metrics(first, true)
  if (rowTotals) metrics(first + width, false)
  return finish(rows.length + width * (rowTotals ? 2 : 1))
}

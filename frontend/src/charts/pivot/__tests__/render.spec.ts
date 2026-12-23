// Laying out a pivot table (US-53): where cells, subtotals and totals go, what is blank, empty or
// not returned, and refusing results whose groups cannot be told apart. The result columns have
// `null` for "no grain" etc., as the backend sends them.
import { describe, expect, it } from 'vitest'
import type { CellValue, PivotChartSpec, PivotTotals, QueryResult, ResultColumn } from '../../../api/types'
import type { PivotLine, PivotOutput } from '../../types'
import { pivotModule } from '../index'
import { AMBIGUOUS_GROUPS, LIMIT_TOO_SMALL } from '../render'

const NONE = { fieldId: null, aggregation: null, timeGrain: null }
const column = (c: Partial<Record<keyof ResultColumn, unknown>>) => ({ ...NONE, ...c }) as unknown as ResultColumn
const REGION = column({ key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '大区', dataType: 'STRING' })
const PROVINCE = column({ key: 'd1', kind: 'DIMENSION', fieldId: 108, label: '省份', dataType: 'STRING' })
const QUARTER = column({ key: 's0', kind: 'SERIES', fieldId: 102, label: '季度', dataType: 'DATE', timeGrain: 'QUARTER' })
const AMOUNT = column({ key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' })
const CUSTOMERS = column({ key: 'm1', kind: 'MEASURE', fieldId: 105, label: '客户', dataType: 'INTEGER', aggregation: 'COUNT_DISTINCT' })

const Q1 = '2026-01-01'
const Q2 = '2026-04-01'
const Q3 = '2026-07-01'

const spec: PivotChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'PIVOT',
  dimensions: [{ fieldId: 101 }, { fieldId: 108 }],
  series: [{ fieldId: 102, timeGrain: 'QUARTER' }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }, { fieldId: 105, aggregation: 'COUNT_DISTINCT' }],
}

function level(rowDimensionCount: number, bySeries: boolean, rows: CellValue[][], truncated = false): PivotTotals {
  return { rowDimensionCount, bySeries, truncated, rows }
}

function resultOf(columns: ResultColumn[], rows: CellValue[][], totals: PivotTotals[], truncated = false): QueryResult {
  return { columns, rows, rowCount: rows.length, truncated, limit: 10000, totals }
}

/** 华东: 上海 (Q1, Q2), 江苏 (Q1, its amount empty); no region: one province in Q2. */
const full = resultOf(
  [REGION, PROVINCE, QUARTER, AMOUNT, CUSTOMERS],
  [
    ['华东', '上海', Q1, 10, 100],
    ['华东', '上海', Q2, 20, 100],
    ['华东', '江苏', Q1, null, 100],
    [null, '其他', Q2, 5, 1],
  ],
  [
    level(0, true, [[Q1, 10, 180], [Q2, 25, 101]]),
    level(2, false, [['华东', '上海', 30, 150], ['华东', '江苏', null, 100], [null, '其他', 5, 1]]),
    level(1, true, [['华东', Q1, 10, 180], ['华东', Q2, 20, 100], [null, Q2, 5, 1]]),
    level(1, false, [['华东', 30, 230], [null, 5, 1]]),
    level(0, false, [[35, 231]]),
  ],
)

const without = (result: QueryResult, ...levels: [number, boolean][]): QueryResult => ({
  ...result,
  totals: result.totals?.filter((t) => !levels.some(([k, s]) => t.rowDimensionCount === k && t.bySeries === s)),
})

function layout(result: QueryResult, s: PivotChartSpec = spec): PivotOutput {
  const output = pivotModule.render(s, result)
  if (output.kind !== 'pivot') throw new Error(`not a pivot: ${JSON.stringify(output)}`)
  return output
}

/** Cells by column index; "" where nothing is drawn. */
const cellsOf = (line: PivotLine, columns: number) => Array.from({ length: columns }, (_, i) => line.cells.get(i) ?? '')

describe('rows × columns', () => {
  const output = layout(full)

  it('splits the columns by role, with measure headers', () => {
    expect(output.rowDimensions.map((c) => c.label)).toEqual(['大区', '省份'])
    expect(output.columnDimensions.map((c) => c.label)).toEqual(['季度'])
    expect(output.measures.map((c) => c.label)).toEqual(['金额（求和）', '客户（去重计数）'])
    expect(output.columns).toEqual([[Q1], [Q2]])
    expect(output.pageSize).toBe(20)
  })

  it('puts every cell in its row and column; no data has no cell, an empty value is null', () => {
    expect(output.rows.map((r) => [r.keys, cellsOf(r, 2), r.total])).toEqual([
      [['华东', '上海'], [[10, 100], [20, 100]], [30, 150]],
      [['华东', '江苏'], [[null, 100], ''], [null, 100]],
      [[null, '其他'], ['', [5, 1]], [5, 1]],
    ])
  })

  it('puts each subtotal after the last row of its group, as computed by the database', () => {
    expect(output.subtotals.map((s) => [s.level, s.keys, s.lastRow, cellsOf(s, 2), s.total])).toEqual([
      [1, ['华东'], 1, [[10, 180], [20, 100]], [30, 230]],
      [1, [null], 2, ['', [5, 1]], [5, 1]],
    ])
  })

  it('has the column totals and the grand total', () => {
    expect(output.columnTotals && cellsOf(output.columnTotals, 2)).toEqual([[10, 180], [25, 101]])
    expect(output.columnTotals?.total).toEqual([35, 231])
    expect(output.hasRowTotals).toBe(true)
  })

  it('does not depend on the order of the levels', () => {
    expect(layout({ ...full, totals: [...(full.totals ?? [])].reverse() })).toEqual(output)
  })
})

describe('options (PivotOptions)', () => {
  it('column totals off: the level is still the column list, but there is no bottom line', () => {
    const output = layout(without(full, [0, false]), { ...spec, options: { showColumnTotals: false } })
    expect(output.columns).toEqual([[Q1], [Q2]])
    expect(output.columnTotals).toBeNull()
    expect(output.hasRowTotals).toBe(true)
  })

  it('row totals off: no totals on the right, on any line', () => {
    const output = layout(without(full, [2, false], [1, false], [0, false]), { ...spec, options: { showRowTotals: false } })
    expect(output.hasRowTotals).toBe(false)
    expect([...output.rows, ...output.subtotals, output.columnTotals].map((l) => l?.total)).toEqual(Array(6).fill(null))
  })

  it('grand total off: only that cell is missing; subtotals off: no subtotal lines', () => {
    const output = layout(without(full, [0, false], [1, true], [1, false]), {
      ...spec,
      options: { showGrandTotal: false, showSubtotals: false, pageSize: 100 },
    })
    expect(output.columnTotals?.total).toBeNull()
    expect(output.rows[0].total).toEqual([30, 150])
    expect(output.subtotals).toEqual([])
    expect(output.pageSize).toBe(100)
  })
})

describe('without column dimensions', () => {
  const result = resultOf(
    [REGION, PROVINCE, AMOUNT],
    [['华东', '上海', 30], ['华东', '江苏', 7], ['华南', '广东', 5]],
    [level(1, false, [['华东', 37], ['华南', 5]]), level(0, false, [[42]])],
  )

  it('has one column combination for the measures, subtotals and a bottom line, no row totals', () => {
    const output = layout(result, { ...spec, series: [] })
    expect(output.columns).toEqual([[]])
    expect(output.rows.map((r) => cellsOf(r, 1))).toEqual([[[30]], [[7]], [[5]]])
    expect(output.subtotals.map((s) => [s.keys, s.lastRow, cellsOf(s, 1), s.total])).toEqual([
      [['华东'], 1, [[37]], null],
      [['华南'], 2, [[5]], null],
    ])
    expect(output.columnTotals && cellsOf(output.columnTotals, 1)).toEqual([[42]])
    expect(output.columnTotals?.total).toBeNull()
    expect(output.hasRowTotals).toBe(false)
  })

  it('column totals off: no level (0, false), no bottom line', () => {
    expect(layout(without(result, [0, false])).columnTotals).toBeNull()
  })
})

it('3 rows: subtotals of the inner group come before those of the outer one', () => {
  const CITY = column({ key: 'd2', kind: 'DIMENSION', fieldId: 106, label: '市', dataType: 'STRING' })
  const output = layout(
    resultOf(
      [REGION, PROVINCE, CITY, AMOUNT],
      // The same city name under another province is another row, and another group.
      [['华东', '江苏', '南京', 1], ['华东', '江苏', '苏州', 2], ['华东', '浙江', '苏州', 3], ['华南', '江苏', '南京', 4]],
      [
        level(2, false, [['华东', '江苏', 3], ['华东', '浙江', 3], ['华南', '江苏', 4]]),
        level(1, false, [['华东', 6], ['华南', 4]]),
      ],
    ),
  )
  expect(output.subtotals.map((s) => [s.lastRow, s.keys, s.cells.get(0)])).toEqual([
    [1, ['华东', '江苏'], [3]],
    [2, ['华东', '浙江'], [3]],
    [2, ['华东'], [6]],
    [3, ['华南', '江苏'], [4]],
    [3, ['华南'], [4]],
  ])
})

describe('truncated results', () => {
  it('keeps columns that only the column totals have', () => {
    const cut = { ...full, truncated: true, totals: full.totals?.map((t) => (t.bySeries && t.rowDimensionCount === 0 ? level(0, true, [...t.rows, [Q3, 7, 7]]) : t)) }
    const output = layout(cut)
    expect(output.columns).toEqual([[Q1], [Q2], [Q3]])
    expect(output.rows.every((r) => !r.cells.has(2))).toBe(true)
    // Not cut off itself, so a subtotal without a value there has no data.
    expect(output.subtotals.every((s) => !s.cells.has(2))).toBe(true)
  })

  const Q4 = '2026-10-01'
  const Q5 = '2027-01-01'
  const AMOUNT_ONLY = [REGION, PROVINCE, QUARTER, AMOUNT]

  it('cut off within the last group: its later subtotals are not returned, never blank', () => {
    // Limit 4: 海南 (Q1, Q3) did not fit completely and was left out; the 5th subtotal, 华南 Q4, was cut.
    const cut = resultOf(
      AMOUNT_ONLY,
      [['华东', '上海', Q1, 1], ['华南', '广东', Q2, 2], ['华南', '广东', Q4, 4]],
      [
        level(0, true, [Q1, Q2, Q3, Q4, Q5].map((q) => [q, 9])),
        level(1, true, [['华东', Q1, 1], ['华南', Q1, 5], ['华南', Q2, 2], ['华南', Q3, 6]], true),
      ],
      true,
    )
    const output = layout({ ...cut, limit: 4 })
    expect(output.subtotals.map((s) => cellsOf(s, 5))).toEqual([
      [[1], '', '', '', ''],
      // Q4 has a cell above it; Q5 may have rows that were left out.
      [[5], [2], [6], 'not-returned', 'not-returned'],
    ])
  })

  it('cut off after the last group shown: that group is complete, columns without data stay blank', () => {
    // Limit 3: the subtotals of the two regions after 华东 were fetched, but are not shown.
    const cut = resultOf(
      AMOUNT_ONLY,
      [['华东', '上海', Q1, 1], ['华东', '江苏', Q1, 2], ['华东', '浙江', Q1, 3]],
      [level(0, true, [[Q1, 9], [Q2, 9]]), level(1, true, [['华东', Q1, 6]], true)],
      true,
    )
    const output = layout({ ...cut, limit: 3 })
    expect(output.subtotals.map((s) => cellsOf(s, 2))).toEqual([[[6], '']])
  })

  it('only the last group is affected, for 40 regions × 10 provinces × 4 quarters (PR #460 review)', () => {
    // Limit 100: shown up to R03, which has no Q4; 11 of the 100 subtotals fetched belong to R01～R03.
    const quarters = [Q1, Q2, Q3, Q4]
    const regions = ['R01', 'R02', 'R03']
    const has = (region: string, q: string) => region !== 'R03' || q !== Q4
    const cells = regions.flatMap((r) =>
      Array.from({ length: 10 }, (_, p) => quarters.filter((q) => has(r, q)).map((q) => [r, `P${p}`, q, 1])).flat())
    const subtotals = regions.flatMap((r) => quarters.filter((q) => has(r, q)).map((q) => [r, q, 10]))
    expect(subtotals).toHaveLength(11)
    // 80 cells of R01 and R02, then 6 provinces of R03: the 7th does not fit.
    const cut = resultOf(AMOUNT_ONLY, cells.slice(0, 98), [
      level(0, true, quarters.map((q) => [q, 9])),
      level(1, true, subtotals, true),
    ], true)
    const output = layout({ ...cut, limit: 100 })
    expect(output.subtotals.map((s) => s.cells.size)).toEqual([4, 4, 3])
    expect(cellsOf(output.subtotals[2], 4)).toEqual([[10], [10], [10], ''])
  })

  it('a row or subtotal without its row total says so instead of staying blank', () => {
    const output = layout({
      ...full,
      totals: full.totals?.map((t) => (t.bySeries || t.rowDimensionCount === 0 ? t : { ...t, rows: t.rows.slice(0, -1) })),
    })
    expect(output.rows.map((r) => r.total)).toEqual([[30, 150], [null, 100], 'not-returned'])
    expect(output.subtotals.map((s) => s.total)).toEqual([[30, 230], 'not-returned'])
  })

  it('nothing left within the limit: says to raise it, instead of "没有数据"', () => {
    const empty = resultOf(full.columns, [], [])
    expect(pivotModule.render(spec, { ...empty, truncated: true })).toEqual({ kind: 'error', message: LIMIT_TOO_SMALL })
    const draws = pivotModule.drawsEmptyResult as (r: QueryResult) => boolean
    expect(draws({ ...empty, truncated: true })).toBe(true)
    expect(draws(empty)).toBe(false)
  })
})

describe('groups that look the same after JSON parsing are refused', () => {
  const refused = { kind: 'error', message: AMBIGUOUS_GROUPS }
  const big = JSON.parse('[9007199254740992, 9007199254740993]') as number[]
  const ID = column({ key: 'd0', kind: 'DIMENSION', label: '编号', dataType: 'INTEGER' })
  const ID_COLUMN = { ...ID, key: 's0', kind: 'SERIES' as const }

  it('two rows', () => {
    expect(pivotModule.render(spec, resultOf([ID, AMOUNT], [[big[0], 1], [big[1], 2]], []))).toEqual(refused)
  })

  it('two rows without a common column, by their row totals', () => {
    const result = resultOf(
      [ID, QUARTER, AMOUNT],
      [[big[0], Q1, 1], [big[1], Q2, 2]],
      [level(0, true, [[Q1, 1], [Q2, 2]]), level(1, false, [[big[0], 1], [big[1], 2]])],
    )
    expect(pivotModule.render(spec, result)).toEqual(refused)
  })

  it('two columns', () => {
    const result = resultOf(
      [REGION, ID_COLUMN, AMOUNT],
      [['华东', big[0], 1], ['华南', big[1], 2]],
      [level(0, true, [[big[0], 1], [big[1], 2]])],
    )
    expect(pivotModule.render(spec, result)).toEqual(refused)
  })

  it('a group that comes back after another one', () => {
    const rows: CellValue[][] = [[null, 'a', 1], ['华东', 'b', 2], [null, 'c', 3]]
    expect(pivotModule.render(spec, resultOf([REGION, PROVINCE, AMOUNT], rows, []))).toEqual(refused)
  })

  it('a row that comes back after another one, in another column', () => {
    const result = resultOf(
      [REGION, QUARTER, AMOUNT],
      [[null, Q1, 1], ['华东', Q1, 2], [null, Q2, 3]],
      [level(0, true, [[Q1, 3], [Q2, 3]])],
    )
    expect(pivotModule.render(spec, result)).toEqual(refused)
  })

  it('two columns, also when the column totals are not shown and no row has both', () => {
    const result = resultOf(
      [REGION, ID_COLUMN, AMOUNT],
      [['华东', big[0], 1], ['华南', big[1], 2]],
      [level(0, true, [[big[0], 1], [big[1], 2]])],
    )
    expect(pivotModule.render({ ...spec, options: { showColumnTotals: false } }, result)).toEqual(refused)
  })

  it('but not values that only look alike as text', () => {
    const rows: CellValue[][] = [['1', 1], ['null', 2], [null, 3]]
    expect(layout(resultOf([REGION, AMOUNT], rows, [])).rows).toHaveLength(3)
  })
})

it('a result that breaks the contract throws (the container shows a failure)', () => {
  expect(() => pivotModule.render(spec, { ...full, totals: [] })).toThrow('column totals')
  const unknown = { ...full, rows: [...full.rows, ['华北', '北京', Q3, 1, 1]] }
  expect(() => pivotModule.render(spec, unknown)).toThrow('unknown column')
})

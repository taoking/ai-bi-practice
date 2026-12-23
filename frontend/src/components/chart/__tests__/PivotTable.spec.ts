// What a pivot table looks like (US-53): merged headers, subtotals and totals in place, paging with
// groups that go on ("续"), and telling no data, an empty value and "not returned" apart. The output
// comes from the real chart type module.
import { afterEach, describe, expect, it } from 'vitest'
import { flushPromises, mount, type DOMWrapper } from '@vue/test-utils'
import { ElPagination } from 'element-plus'
import type { CellValue, PivotChartSpec, PivotOptions, PivotTotals, QueryResult, ResultColumn } from '../../../api/types'
import { chartTypes, type PivotOutput } from '../../../charts/index'
import PivotTable from '../PivotTable.vue'

const NONE = { fieldId: null, aggregation: null, timeGrain: null }
const column = (c: Partial<Record<keyof ResultColumn, unknown>>) => ({ ...NONE, ...c }) as unknown as ResultColumn
const row = (key: string, label: string) => column({ key, kind: 'DIMENSION', label, dataType: 'STRING' })
const YEAR = column({ key: 's0', kind: 'SERIES', label: '年', dataType: 'DATE', timeGrain: 'YEAR' })
const QUARTER = column({ key: 's1', kind: 'SERIES', label: '季度', dataType: 'DATE', timeGrain: 'QUARTER' })
const AMOUNT = column({ key: 'm0', kind: 'MEASURE', label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' })
const CUSTOMERS = column({ key: 'm1', kind: 'MEASURE', label: '客户', dataType: 'INTEGER', aggregation: 'COUNT_DISTINCT' })

const spec: PivotChartSpec = { specVersion: 1, datasetId: 1, chartType: 'PIVOT', dimensions: [], measures: [] }
const level = (rowDimensionCount: number, bySeries: boolean, rows: CellValue[][], truncated = false): PivotTotals => ({
  rowDimensionCount, bySeries, truncated, rows,
})

function layout(columns: ResultColumn[], rows: CellValue[][], totals: PivotTotals[], options: PivotOptions = {}, more: Partial<QueryResult> = {}) {
  const result: QueryResult = { columns, rows, rowCount: rows.length, truncated: false, limit: 10000, totals, ...more }
  const output = chartTypes.render({ ...spec, options }, result)
  if (output.kind !== 'pivot') throw new Error(JSON.stringify(output))
  return output
}

const mountPivot = (output: PivotOutput) => mount(PivotTable, { props: { output }, attachTo: document.body })
type Wrapper = ReturnType<typeof mountPivot>

/** Text, with its size when it spans more than one column (x) or row (y): "华东 y3". */
function describeCell(cell: DOMWrapper<Element>): string {
  const x = cell.attributes('colspan') ?? '1'
  const y = cell.attributes('rowspan') ?? '1'
  return [cell.text(), x === '1' ? '' : `x${x}`, y === '1' ? '' : `y${y}`].filter(Boolean).join(' ')
}
const cellsOf = (line: DOMWrapper<Element>, selector: string) => line.findAll(selector).map(describeCell)
const headerRows = (w: Wrapper) => w.findAll('thead tr').map((r) => cellsOf(r, 'th'))
const bodyLines = (w: Wrapper) => w.findAll('tbody tr').map((r) => [cellsOf(r, 'th'), cellsOf(r, 'td')])
const names = (w: Wrapper) => w.findAll('tbody tr').map((r) => cellsOf(r, 'th'))
const totalLine = (w: Wrapper) => w.findAll('[data-testid="pivot-total"]').map((r) => [cellsOf(r, 'th'), cellsOf(r, 'td')])

async function goTo(w: Wrapper, page: number): Promise<void> {
  w.findComponent(ElPagination).vm.$emit('update:current-page', page)
  await flushPromises()
}

afterEach(() => {
  document.body.innerHTML = ''
})

const Q = (year: number, quarter: number): [string, string] => [`${year}-01-01`, `${year}-${['01', '04', '07', '10'][quarter - 1]}-01`]
const [A, B, C] = [Q(2025, 3), Q(2025, 4), Q(2026, 1)]

/** 华东 has 上海 and 江苏; no region: 其他. Columns: 2025 Q3, 2025 Q4, 2026 Q1 × amount, customers. */
const full = () =>
  layout(
    [row('d0', '大区'), row('d1', '省份'), YEAR, QUARTER, AMOUNT, CUSTOMERS],
    [
      ['华东', '上海', ...A, 10.256, 100],
      ['华东', '上海', ...C, 20, 100],
      ['华东', '江苏', ...A, null, 100],
      [null, '其他', ...B, 5, 0],
    ],
    [
      level(0, true, [[...A, 10.256, 180], [...B, 5, 0], [...C, 20, 100]]),
      level(2, false, [['华东', '上海', 30.256, 150], ['华东', '江苏', null, 100], [null, '其他', 5, 0]]),
      level(1, true, [['华东', ...A, 10.256, 180], ['华东', ...C, 20, 100], [null, ...B, 5, 0]]),
      level(1, false, [['华东', 30.256, 230], [null, 5, 0]]),
      level(0, false, [[35.256, 230]]),
    ],
  )

describe('layout', () => {
  it('merges the column headers of a group, with the measures innermost and the row totals last', () => {
    const w = mountPivot(full())
    const measures = ['金额（求和）', '客户（去重计数）']
    expect(headerRows(w)).toEqual([
      ['年 x2', '2025 x4', '2026 x2', '总计 x2 y2'],
      ['季度 x2', '2025 Q3 x2', '2025 Q4 x2', '2026 Q1 x2'],
      ['大区', '省份', ...measures, ...measures, ...measures, ...measures],
    ])
  })

  it('merges the row headers of a group; its subtotal comes after its last row', () => {
    const w = mountPivot(full())
    expect(bodyLines(w)).toEqual([
      [['华东 y2', '上海'], ['10.26', '100', '', '', '20', '100', '30.26', '150']],
      [['江苏'], ['—', '100', '', '', '', '', '—', '100']],
      [['华东 小计 x2'], ['10.26', '180', '', '', '20', '100', '30.26', '230']],
      [['—', '其他'], ['', '', '5', '0', '', '', '5', '0']],
      [['— 小计 x2'], ['', '', '5', '0', '', '', '5', '0']],
    ])
    expect(w.findAll('tbody tr').map((r) => r.attributes('data-testid'))).toEqual([
      'pivot-row', 'pivot-row', 'pivot-subtotal', 'pivot-row', 'pivot-subtotal',
    ])
    expect(totalLine(w)).toEqual([[['总计 x2'], ['10.26', '180', '5', '0', '20', '100', '35.26', '230']]])
  })

  it('with 3 row dimensions, outer groups span the subtotals inside them', () => {
    const rows: CellValue[][] = [['华东', '江苏', '南京', 1], ['华东', '江苏', '苏州', 2], ['华东', '浙江', '苏州', 3], ['华南', '浙江', '苏州', 4]]
    const w = mountPivot(
      layout([row('d0', '大区'), row('d1', '省份'), row('d2', '市'), AMOUNT], rows, [
        level(2, false, [['华东', '江苏', 3], ['华东', '浙江', 3], ['华南', '浙江', 4]]),
        level(1, false, [['华东', 6], ['华南', 4]]),
        level(0, false, [[10]]),
      ]),
    )
    expect(bodyLines(w)).toEqual([
      [['华东 y5', '江苏 y2', '南京'], ['1']],
      [['苏州'], ['2']],
      [['江苏 小计 x2'], ['3']],
      [['浙江', '苏州'], ['3']],
      [['浙江 小计 x2'], ['3']],
      [['华东 小计 x3'], ['6']],
      // Same province and city names as above, but another region.
      [['华南 y2', '浙江', '苏州'], ['4']],
      [['浙江 小计 x2'], ['4']],
      [['华南 小计 x3'], ['4']],
    ])
    // Every line fills the table: header cells of its own, those spanning it, and the values.
    const width = 4
    const covered: number[] = Array<number>(9).fill(0)
    w.findAll('tbody tr').forEach((line, i) =>
      line.findAll('th, td').forEach((cell) => {
        for (let y = 0; y < Number(cell.attributes('rowspan') ?? 1); y++) covered[i + y] += Number(cell.attributes('colspan') ?? 1)
      }),
    )
    expect(covered).toEqual(Array(9).fill(width))
  })

  it('without column dimensions: one header row, and one bottom line', () => {
    const w = mountPivot(layout([row('d0', '大区'), AMOUNT, CUSTOMERS], [['华东', 1, 2]], [level(0, false, [[1, 2]])]))
    expect(headerRows(w)).toEqual([['大区', '金额（求和）', '客户（去重计数）']])
    expect(bodyLines(w)).toEqual([[['华东'], ['1', '2']]])
    expect(totalLine(w)).toEqual([[['总计'], ['1', '2']]])
  })

  it('leaves out what is switched off', () => {
    const columns = [row('d0', '大区'), YEAR, AMOUNT]
    const rows: CellValue[][] = [['华东', A[0], 1]]
    const byYear = level(0, true, [[A[0], 1]])
    const noColumnTotals = mountPivot(layout(columns, rows, [byYear, level(1, false, [['华东', 1]])], { showColumnTotals: false }))
    expect(totalLine(noColumnTotals)).toEqual([])
    expect(headerRows(noColumnTotals)[0]).toEqual(['年', '2025', '总计'])

    const noRowTotals = mountPivot(layout(columns, rows, [byYear], { showRowTotals: false }))
    expect(headerRows(noRowTotals)[0]).toEqual(['年', '2025'])
    expect(totalLine(noRowTotals)).toEqual([[['总计'], ['1']]])

    const noGrandTotal = mountPivot(layout(columns, rows, [byYear, level(1, false, [['华东', 1]])], { showGrandTotal: false }))
    expect(totalLine(noGrandTotal)).toEqual([[['总计'], ['1', '']]])
  })

  it('shows values as text, never as HTML', () => {
    const html = '<img src=x onerror=alert(1)>'
    const text = column({ key: 's0', kind: 'SERIES', label: '<b>列</b>', dataType: 'STRING' })
    const w = mountPivot(
      layout([row('d0', '<b>行</b>'), row('d1', '省份'), text, AMOUNT], [[html, html, html, 1]], [
        level(0, true, [[html, 1]]), level(1, true, [[html, html, 1]]), level(1, false, [[html, 1]]), level(2, false, [[html, html, 1]]),
      ]),
    )
    expect(w.findAll('img, table b')).toHaveLength(0)
    expect(names(w)).toEqual([[html, html], [`${html} 小计 x2`]])
    expect(headerRows(w)[0]).toEqual(['<b>列</b> x2', html, '总计'])
  })
})

it('no data, an empty value and a value that was cut off look different', () => {
  // Limit 3, reached by the subtotals: 华东's Q4 2025 and row total were cut.
  const w = mountPivot(
    layout(
      [row('d0', '大区'), row('d1', '省份'), QUARTER, AMOUNT],
      [['华北', '北京', A[1], null], ['华东', '上海', B[1], 1], ['华东', '上海', C[1], 2]],
      [
        level(0, true, [[A[1], 9], [B[1], 9], [C[1], 9]]),
        level(2, false, [['华北', '北京', null], ['华东', '上海', 3]]),
        level(1, true, [['华北', A[1], null], ['华东', A[1], 7], ['华东', B[1], 8]], true),
        level(1, false, [['华北', null]], true),
        level(0, false, [[27]]),
      ],
      {},
      { truncated: true, limit: 3 },
    ),
  )
  expect(bodyLines(w)).toEqual([
    [['华北', '北京'], ['—', '', '', '—']],
    [['华北 小计 x2'], ['—', '', '', '—']],
    [['华东', '上海'], ['', '1', '2', '3']],
    [['华东 小计 x2'], ['7', '8', '未返回', '未返回']],
  ])
})

describe('paging', () => {
  /** 3 regions of 25 provinces: rows 0–24, 25–49, 50–74. */
  const regions = ['华东', '华南', '华北']
  const provinces = regions.flatMap((r) => Array.from({ length: 25 }, (_, i): [string, string, number] => [r, `${r}${i}`, i]))
  const paged = (options: PivotOptions = {}) =>
    layout([row('d0', '大区'), row('d1', '省份'), AMOUNT], provinces, [
      level(1, false, regions.map((r) => [r, 300])),
      level(0, false, [[900]]),
    ], options)

  it('counts the finest rows only; a group that goes on has no subtotal yet, and its name again marked "续"', async () => {
    const w = mountPivot(paged())
    const pagination = w.findComponent(ElPagination)
    expect([pagination.props('total'), pagination.props('pageSize'), pagination.props('pageSizes')]).toEqual([75, 20, [20, 50, 100]])
    expect(w.findAll('tbody tr')).toHaveLength(20)
    expect(names(w)[0]).toEqual(['华东 y20', '华东0'])
    expect(w.findAll('[data-testid="pivot-subtotal"]')).toHaveLength(0)

    await goTo(w, 2)
    expect(w.findAll('[data-testid="pivot-row"]')).toHaveLength(20)
    expect(names(w).filter((n) => n.length > 1 || n[0].includes('小计'))).toEqual([
      ['华东（续） y5', '华东20'],
      ['华东 小计 x2'],
      ['华南 y15', '华南0'],
    ])

    await goTo(w, 4)
    expect(names(w)[0]).toEqual(['华北（续） y15', '华北10'])
    expect(names(w).at(-1)).toEqual(['华北 小计 x2'])
  })

  it('a page that starts with a new group is not marked "续"; the totals are on every page', async () => {
    const w = mountPivot(paged({ pageSize: 50 }))
    expect(totalLine(w)).toEqual([[['总计 x2'], ['900']]])
    await goTo(w, 2)
    expect(names(w)[0]).toEqual(['华北 y25', '华北0'])
    expect(totalLine(w)).toEqual([[['总计 x2'], ['900']]])
  })

  it('marks every group that goes on, but the row itself never', async () => {
    const rows = Array.from({ length: 21 }, (_, i): CellValue[] => ['华东', '江苏', `市${i}`, i])
    const w = mountPivot(layout([row('d0', '大区'), row('d1', '省份'), row('d2', '市'), AMOUNT], rows, []))
    await goTo(w, 2)
    expect(names(w)).toEqual([['华东（续）', '江苏（续）', '市20']])
  })

  it('a long name does not push out "（续）" or "小计": only the name can be cut short', async () => {
    const name = '内蒙古自治区及其他很长很长很长很长的名称'
    const rows = Array.from({ length: 21 }, (_, i): CellValue[] => [name, `省${i}`, i])
    const w = mountPivot(layout([row('d0', '大区'), row('d1', '省份'), AMOUNT], rows, [level(1, false, [[name, 210]])]))
    await goTo(w, 2)
    const [continued, subtotal] = [w.get('tbody tr th'), w.get('[data-testid="pivot-subtotal"] th')]
    const parts = (th: Pick<DOMWrapper<Element>, 'get'>) => [th.get('.pivot-table__name').text(), th.get('.pivot-table__suffix').text()]
    expect([parts(continued), parts(subtotal)]).toEqual([[name, '（续）'], [name, '小计']])

    // The name is what does not fit; the title has all of it.
    for (const [th, title] of [[continued, `${name}（续）`], [subtotal, `${name} 小计`]] as const) {
      Object.defineProperty(th.get('.pivot-table__name').element, 'scrollWidth', { value: 300 })
      await th.trigger('mouseover')
      expect(th.attributes('title')).toBe(title)
    }
  })

  it('changing the page size goes to page 1, not to what the page number means now', async () => {
    const w = mountPivot(paged())
    await goTo(w, 3)
    w.findComponent(ElPagination).vm.$emit('update:page-size', 50)
    await flushPromises()
    // Of two pages: el-pagination itself would have gone to the last one.
    expect(w.findComponent(ElPagination).props('currentPage')).toBe(1)
    expect(names(w)[0]).toEqual(['华东 y25', '华东0'])
  })

  it('another page, page size or new data starts at the top, at the same columns', async () => {
    const w = mountPivot(paged())
    const scroller = w.get('[data-testid="pivot-scroller"]').element
    const changes = [
      () => goTo(w, 2),
      () => w.findComponent(ElPagination).vm.$emit('update:page-size', 50),
      () => w.setProps({ output: paged() }),
    ]
    for (const change of changes) {
      scroller.scrollTop = 200
      scroller.scrollLeft = 300
      await change()
      await flushPromises()
      expect([scroller.scrollTop, scroller.scrollLeft]).toEqual([0, 300])
    }
  })

  it('the page size stays with new data, unless the spec changes it', async () => {
    const w = mountPivot(paged())
    const pagination = w.findComponent(ElPagination)
    await goTo(w, 3)
    pagination.vm.$emit('update:page-size', 100)
    await flushPromises()
    expect(pagination.props('currentPage')).toBe(1)
    expect(w.findAll('[data-testid="pivot-row"]')).toHaveLength(75)

    pagination.vm.$emit('update:page-size', 50)
    await goTo(w, 2)
    await w.setProps({ output: paged() })
    expect([pagination.props('currentPage'), pagination.props('pageSize')]).toEqual([1, 50])

    await w.setProps({ output: paged({ pageSize: 100 }) })
    expect(pagination.props('pageSize')).toBe(100)
  })
})

it('each value belongs to the headers above it and on its line, also where they are merged', () => {
  const w = mountPivot(full())
  // By the HTML rules: `scope="row"` / `"col"` with the span, `rowgroup` / `colgroup` would reach further.
  expect(new Set(w.findAll('th').map((th) => th.attributes('scope')))).toEqual(new Set(['row', 'col']))
  /** The cell in every slot of a part of the table. */
  const slots = (part: string) => {
    const grid: DOMWrapper<Element>[][] = []
    w.findAll(`${part} tr`).forEach((line, y) => {
      let x = 0
      line.findAll('th, td').forEach((cell) => {
        while (grid[y]?.[x]) x++
        for (let dy = 0; dy < Number(cell.attributes('rowspan') ?? 1); dy++)
          for (let dx = 0; dx < Number(cell.attributes('colspan') ?? 1); dx++) (grid[y + dy] ??= [])[x + dx] = cell
      })
    })
    return grid
  }
  const [head, body] = [slots('thead'), slots('tbody')]
  const headersOf = (y: number, x: number) => {
    const all = [
      ...body[y].filter((c) => c.attributes('scope') === 'row'),
      ...head.map((line) => line[x]).filter((c) => c.attributes('scope') === 'col'),
    ].map((c) => c.text())
    return all.filter((text, i) => text !== all[i - 1])
  }
  // 江苏, 2025 Q3 customers; the subtotal of 华东, the total amount; 其他, 2025 Q4 amount.
  expect(headersOf(1, 3)).toEqual(['华东', '江苏', '2025', '2025 Q3', '客户（去重计数）'])
  expect(headersOf(2, 8)).toEqual(['华东 小计', '总计', '金额（求和）'])
  expect(headersOf(3, 4)).toEqual(['—', '其他', '2025', '2025 Q4', '金额（求和）'])
})

it('makes room for dates with seconds, as a value or as a row or column', () => {
  const time = (key: string, kind: string, more = {}) => column({ key, kind, label: '时间', dataType: 'DATETIME', ...more })
  const at = '2026-01-01T12:34:56'
  const widths = (rowDimension: ResultColumn, columnDimension: ResultColumn, measure: ResultColumn) => {
    const w = mountPivot(layout([rowDimension, columnDimension, measure], [[at, at, at]], [level(0, true, [[at, at]])], { showRowTotals: false }))
    const { style } = w.get<HTMLElement>('table').element
    return [style.getPropertyValue('--pivot-header-max-width'), style.getPropertyValue('--pivot-column-width')]
  }
  const [r, c, m] = [row('d0', '大区'), { ...row('s0', '列'), kind: 'SERIES' as const }, { ...AMOUNT, dataType: 'STRING' as const }]
  expect(widths(r, c, m)).toEqual(['120px', '120px'])
  expect(widths(time('d0', 'DIMENSION'), c, m)).toEqual(['170px', '120px'])
  expect(widths(r, time('s0', 'SERIES'), m)).toEqual(['120px', '150px'])
  expect(widths(r, c, time('m0', 'MEASURE'))).toEqual(['120px', '150px'])
  // By month there is no time to show.
  expect(widths(time('d0', 'DIMENSION', { timeGrain: 'MONTH' }), time('s0', 'SERIES', { timeGrain: 'MONTH' }), m)).toEqual(['120px', '120px'])
})

it('tells when it is drawn, for every new output', async () => {
  const w = mountPivot(full())
  await flushPromises()
  expect(w.emitted('rendered')).toHaveLength(1)
  await w.setProps({ output: full() })
  await flushPromises()
  expect(w.emitted('rendered')).toHaveLength(2)
})

it('a cell too narrow for its text shows the whole of it on hover, and only then', async () => {
  const w = mountPivot(full())
  const cell = w.get('tbody td')
  Object.defineProperty(cell.element, 'scrollWidth', { value: 300, configurable: true })
  await cell.trigger('mouseover')
  expect(cell.attributes('title')).toBe('10.26')
  Object.defineProperty(cell.element, 'scrollWidth', { value: 0, configurable: true })
  await cell.trigger('mouseover')
  expect(cell.attributes('title')).toBeUndefined()
})

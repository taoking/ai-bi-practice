import { describe, expect, it } from 'vitest'
import type { BarSeriesOption, EChartsOption, LineSeriesOption, PieSeriesOption } from 'echarts'
import type { CellValue, ChartSpec, ChartType, QueryResult, ResultColumn } from '../../api/types'
import { barRegionAmount, kpiTarget, lineMonthSeries, pieRegionQuantity, tableAggregate, tableDetailTruncated } from '../../test/fixtures/queryResults'
import { chartTypes, sameSelections, selectedPoints, type ChartPoint } from '../index'

// Pickers read the result only, so the specs here need no more than their type.
const spec = (chartType: ChartType, options: object = {}) => ({ specVersion: 1, datasetId: 1, chartType, options }) as unknown as ChartSpec
const mark = (seriesIndex: number, dataIndex: number): ChartPoint => ({ kind: 'mark', seriesIndex, dataIndex })
const cell = (row: number, columnKey: string): ChartPoint => ({ kind: 'cell', row, columnKey })
const pick = (type: ChartType, result: QueryResult, point: ChartPoint) => chartTypes.picker(spec(type), result)?.pick(point)

const region: ResultColumn = barRegionAmount.columns[0]
const amount: ResultColumn = barRegionAmount.columns[1]
function resultOf(columns: ResultColumn[], rows: CellValue[][]): QueryResult {
  return { columns, rows, rowCount: rows.length, truncated: false, limit: 1000 }
}
/** One dimension of the given column with one value, and an amount. */
const oneValue = (column: Partial<ResultColumn>, value: CellValue) => resultOf([{ ...region, ...column }, amount], [[value, 1]])

describe('picking raw values (US-64)', () => {
  it('bar: the X value, an empty one included', () => {
    expect(pick('BAR', barRegionAmount, mark(0, 1))).toEqual([{ fieldId: 101, value: '华北' }])
    expect(pick('BAR', barRegionAmount, mark(0, 3))).toEqual([{ fieldId: 101, value: null }])
  })

  it('bar: X and series values with a series dimension; nothing where there is no bar', () => {
    expect(pick('BAR', lineMonthSeries, mark(1, 2))).toEqual([
      { fieldId: 102, timeGrain: 'MONTH', value: '2026-03-01' },
      { fieldId: 101, value: '华北' },
    ])
    expect(pick('BAR', lineMonthSeries, mark(2, 1))).toBeNull() // 华南 has no 2026-02
    expect(pick('BAR', lineMonthSeries, mark(9, 0))).toBeNull()
    expect(pick('BAR', lineMonthSeries, mark(0, 9))).toBeNull()
  })

  it('bar: several measures all stand for the X value', () => {
    expect(pick('BAR', tableAggregate, mark(1, 0))).toEqual([{ fieldId: 101, value: '华东' }])
  })

  it('tells an empty series value from the text "—"', () => {
    const result = resultOf([lineMonthSeries.columns[0], lineMonthSeries.columns[1], amount], [
      ['2026-01-01', null, 1],
      ['2026-01-01', '—', 2],
    ])
    expect(pick('BAR', result, mark(0, 0))?.[1]).toEqual({ fieldId: 101, value: null })
    expect(pick('BAR', result, mark(1, 0))?.[1]).toEqual({ fieldId: 101, value: '—' })
  })

  it('line: follows the time order it is drawn in, not the row order; bar keeps the row order', () => {
    const shuffled = { ...lineMonthSeries, rows: [[null, '华东', 1], ...[...lineMonthSeries.rows].reverse()] as CellValue[][] }
    const months = [0, 1, 2, 3].map((i) => pick('LINE', shuffled, mark(0, i))?.[0].value)
    expect(months).toEqual(['2026-01-01', '2026-02-01', '2026-03-01', null])
    expect(pick('BAR', shuffled, mark(0, 0))?.[0].value).toBeNull()
  })

  it('pie: follows the slice order (by measure), and skips slices without a value', () => {
    const result = resultOf(pieRegionQuantity.columns, [
      ['华南', 160],
      ['西北', null],
      [null, 300],
      ['华东', 520],
    ])
    expect([0, 1, 2].map((i) => pick('PIE', result, mark(0, i)))).toEqual([
      [{ fieldId: 101, value: '华东' }],
      [{ fieldId: 101, value: null }],
      [{ fieldId: 101, value: '华南' }],
    ])
    expect(pick('PIE', result, mark(0, 3))).toBeNull()
  })

  it('summary table: the value of that dimension column only; measures and detail tables cannot be clicked', () => {
    const twoDimensions = resultOf([region, { ...lineMonthSeries.columns[0], key: 'd1' }, amount], [['华东', '2026-01-01', 5]])
    expect(pick('TABLE', twoDimensions, cell(0, 'd0'))).toEqual([{ fieldId: 101, value: '华东' }])
    expect(pick('TABLE', twoDimensions, cell(0, 'd1'))).toEqual([{ fieldId: 102, timeGrain: 'MONTH', value: '2026-01-01' }])
    expect(pick('TABLE', twoDimensions, cell(0, 'm0'))).toBeNull()
    expect(pick('TABLE', twoDimensions, cell(1, 'd0'))).toBeNull()
    expect(pick('TABLE', tableDetailTruncated, cell(0, 'c0'))).toBeNull()
  })

  it('KPI cards have no picker', () => {
    expect(chartTypes.picker(spec('KPI'), kpiTarget)).toBeNull()
  })
})

describe('what cannot be clicked (CR-006 §3.2)', () => {
  it.each<[string, Partial<ResultColumn>, CellValue]>([
    ['a decimal', { dataType: 'DECIMAL' }, 1.5],
    ['an empty decimal', { dataType: 'DECIMAL' }, null],
    ['a date-time without a grain', { dataType: 'DATETIME' }, '2026-01-01T08:00:00'],
    ['an integer beyond the safe range', { dataType: 'INTEGER' }, 2 ** 53],
    ['a string over 1000 characters', {}, 'x'.repeat(1001)],
  ])('%s', (_name, column, value) => {
    const result = oneValue(column, value)
    for (const type of ['BAR', 'LINE', 'PIE'] as const) expect(pick(type, result, mark(0, 0))).toBeNull()
    expect(pick('TABLE', result, cell(0, 'd0'))).toBeNull()
  })

  it.each<[string, Partial<ResultColumn>, CellValue]>([
    ['the largest safe integer', { dataType: 'INTEGER' }, Number.MAX_SAFE_INTEGER],
    ['a string of 1000 characters', {}, 'x'.repeat(1000)],
    ['an empty string', {}, ''],
    ['false', { dataType: 'BOOLEAN' }, false],
    ['a date without a grain', { dataType: 'DATE' }, '2026-01-05'],
    ['a date-time by month', { dataType: 'DATE', timeGrain: 'MONTH' }, '2026-01-01'],
  ])('but %s can', (_name, column, value) => {
    expect(pick('BAR', oneValue(column, value), mark(0, 0))?.[0].value).toBe(value)
  })

  // The backend writes absent grains and aggregations as `null`; the generated types do not allow it.
  describe('with columns as the backend sends them (`null`, not a missing key)', () => {
    const wire = (dataType: string, value: CellValue) =>
      resultOf(
        [
          { key: 'd0', kind: 'DIMENSION', fieldId: 5, label: '时间', dataType, aggregation: null, timeGrain: null },
          { ...amount, timeGrain: null },
        ] as unknown as ResultColumn[],
        [[value, 1]],
      )
    const types: [ChartType, ChartPoint][] = [
      ['BAR', mark(0, 0)],
      ['LINE', mark(0, 0)],
      ['PIE', mark(0, 0)],
      ['TABLE', cell(0, 'd0')],
    ]

    it.each(types)('%s: a date-time without a grain cannot be clicked nor offered', (type, point) => {
      const result = wire('DATETIME', '2026-01-01T08:00:00')
      expect(pick(type, result, point)).toBeNull()
      expect(chartTypes.crossFilterFields(spec(type), result)).toEqual([])
    })

    it.each(types)('%s: a date without a grain can, and its condition has no `timeGrain` key', (type, point) => {
      const result = wire('DATE', '2026-01-05')
      expect(pick(type, result, point)).toStrictEqual([{ fieldId: 5, value: '2026-01-05' }])
      expect(chartTypes.crossFilterFields(spec(type), result)).toStrictEqual([{ fieldId: 5 }])
    })
  })

  it('leaves out only the field that cannot be a condition; one bad value blocks the whole point', () => {
    const decimalX = resultOf([{ ...region, dataType: 'DECIMAL' }, lineMonthSeries.columns[1], amount], [[1.5, '华东', 1]])
    expect(pick('BAR', decimalX, mark(0, 0))).toEqual([{ fieldId: 101, value: '华东' }])
    const hugeX = resultOf([{ ...region, dataType: 'INTEGER' }, lineMonthSeries.columns[1], amount], [[2 ** 60, '华东', 1]])
    expect(pick('BAR', hugeX, mark(0, 0))).toBeNull()
  })

  it('lists the fields a chart offers', () => {
    expect(chartTypes.crossFilterFields(spec('LINE'), lineMonthSeries)).toEqual([{ fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 101 }])
    expect(chartTypes.crossFilterFields(spec('BAR'), oneValue({ dataType: 'DECIMAL' }, 1.5))).toEqual([])
    expect(chartTypes.crossFilterFields(spec('TABLE'), tableDetailTruncated)).toEqual([])
    // A type without clicks offers nothing, even with dimension columns (as pivot tables have).
    expect(chartTypes.crossFilterFields(spec('KPI'), lineMonthSeries)).toEqual([])
  })
})

describe('comparing selections', () => {
  const x = { fieldId: 102, timeGrain: 'MONTH', value: '2026-01-01' } as const
  const s = { fieldId: 101, value: '华东' }

  it('ignores the order, nothing else', () => {
    expect(sameSelections([x, s], [s, x])).toBe(true)
    expect(sameSelections([x], [x, s])).toBe(false)
    expect(sameSelections([x], [{ ...x, timeGrain: 'YEAR' }])).toBe(false)
    expect(sameSelections([{ fieldId: 1, value: 1 }], [{ fieldId: 1, value: '1' }])).toBe(false)
    expect(sameSelections([{ fieldId: 1, value: null }], [{ fieldId: 1, value: '' }])).toBe(false)
  })

  it('knows when the selected part is not on the chart (any more)', () => {
    const shows = (result: QueryResult, value: CellValue) => chartTypes.showsSelection(spec('BAR'), result, [{ fieldId: 101, value }])
    expect(shows(barRegionAmount, null)).toBe(true)
    expect(shows(barRegionAmount, '西北')).toBe(false)
    expect(shows({ ...barRegionAmount, rows: [], rowCount: 0 }, '华东')).toBe(false)
    // 华南 and 2026-02 are both there, but not together.
    expect(chartTypes.showsSelection(spec('LINE'), lineMonthSeries, [{ ...x, value: '2026-02-01' }, { fieldId: 101, value: '华南' }])).toBe(false)
  })
})

describe('highlighting the selected part', () => {
  function clickable(type: ChartType, result: QueryResult, point: ChartPoint | null, options: object = {}) {
    const s = spec(type, options)
    const output = chartTypes.render(s, result)
    const picker = chartTypes.picker(s, result)
    if (output.kind !== 'echarts' || !picker) throw new Error('expected a clickable ECharts chart')
    const isSelected = point && selectedPoints(picker, picker.pick(point) ?? [])
    return { base: output.option.series, series: chartTypes.get(type).clickableSeries?.(output.option as EChartsOption, isSelected) }
  }
  const dimmed = { itemStyle: { opacity: 0.3 }, label: { opacity: 1 } }

  it('bar: fades the other bars', () => {
    const [only] = clickable('BAR', barRegionAmount, mark(0, 1)).series as BarSeriesOption[]
    expect(only.data).toEqual([{ value: 12890.5, ...dimmed }, 9800, { value: 7650.25, ...dimmed }, { value: 120, ...dimmed }])
  })

  it('pie: fades the other slices', () => {
    const [only] = clickable('PIE', pieRegionQuantity, mark(0, 3)).series as PieSeriesOption[]
    expect(only.data?.slice(2)).toEqual([{ name: '华南', value: 160, ...dimmed }, { name: '—', value: 10 }])
  })

  it.each(['BAR', 'PIE'] as const)('%s: draws the plain series with nothing selected', (type) => {
    const { base, series } = clickable(type, pieRegionQuantity, null)
    expect(series).toEqual(base)
  })

  it('line: marks the selected point, also with "显示数据点" off, and fades the other lines', () => {
    const [east, north] = clickable('LINE', lineMonthSeries, mark(0, 1), { showPoints: false, area: true }).series as LineSeriesOption[]
    expect(east).toMatchObject({ showSymbol: true, showAllSymbol: true, lineStyle: { opacity: 1 }, areaStyle: { opacity: 0.7 } })
    expect(east.data?.[0]).toMatchObject({ value: 4200.5, itemStyle: { opacity: 0 } })
    expect(east.data?.[1]).toEqual({ value: 3890, symbol: 'circle', symbolSize: 12 })
    expect(north).toMatchObject({ showSymbol: false, lineStyle: { opacity: 0.3 }, itemStyle: { opacity: 0.3 }, data: [3100, 2900, 3800] })
    expect((north.areaStyle as { opacity: number }).opacity).toBeCloseTo(0.21)
  })

  it('line: answers clicks on the line itself, and sets everything a selection changes back (the options are merged)', () => {
    const { base, series } = clickable('LINE', lineMonthSeries, null, { showPoints: false })
    const [line] = series as LineSeriesOption[]
    const selected = (clickable('LINE', lineMonthSeries, mark(0, 1), { showPoints: false }).series as LineSeriesOption[])[0]
    expect(line).toEqual({
      ...(base as LineSeriesOption[])[0],
      triggerEvent: true,
      showSymbol: false,
      showAllSymbol: 'auto',
      lineStyle: { opacity: 1 },
      itemStyle: { opacity: 1 },
    })
    expect(Object.keys(line).sort()).toEqual(Object.keys(selected).sort())
  })
})

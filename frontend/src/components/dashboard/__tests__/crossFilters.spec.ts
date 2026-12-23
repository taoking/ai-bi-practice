import { describe, expect, it } from 'vitest'
import type { CrossFilterSelection, DashboardLayoutItem, Id, ResultColumn } from '../../../api/types'
import {
  crossFiltersForChart,
  crossFiltersForSql,
  describeSelections,
  reconcileSelections,
  type ChartSelection,
} from '../crossFilters'

const east: CrossFilterSelection = { fieldId: 101, value: '华东' }
const march: CrossFilterSelection = { fieldId: 102, timeGrain: 'MONTH', value: '2026-03-01' }

function selected(sourceChartId: Id, ...selections: CrossFilterSelection[]): ChartSelection {
  return { sourceChartId, selections, label: '' }
}

function source(chartId: Id, crossFilter: DashboardLayoutItem['crossFilter']): DashboardLayoutItem {
  return { chartId, x: 0, y: 0, w: 6, h: 4, crossFilter }
}

describe('describeSelections (US-64)', () => {
  const columns = [
    { key: 'd0', kind: 'DIMENSION', fieldId: 102, label: '下单日期', dataType: 'DATE', timeGrain: 'MONTH' },
    { key: 's0', kind: 'SERIES', fieldId: 101, label: '区域', dataType: 'STRING', timeGrain: null },
    { key: 'd1', kind: 'DIMENSION', fieldId: 106, label: '是否已付款', dataType: 'BOOLEAN', timeGrain: null },
    // A measure on the same field must not lend its name.
    { key: 'm0', kind: 'MEASURE', fieldId: 105, label: '数量', dataType: 'INTEGER', aggregation: 'SUM' },
  ] as unknown as ResultColumn[]

  it.each<[string, CrossFilterSelection[]]>([
    ['下单日期 = 2026-03，区域 = 华东', [march, east]],
    ['区域 为空', [{ fieldId: 101, value: null }]],
    ['区域 = （空字符串）', [{ fieldId: 101, value: '' }]],
    ['是否已付款 = 否', [{ fieldId: 106, value: false }]],
    ['字段 #105 = 3', [{ fieldId: 105, value: 3 }]],
  ])('%s', (text, selections) => {
    expect(describeSelections(selections, columns)).toBe(text)
  })
})

describe('crossFiltersForChart (US-64)', () => {
  const charts = new Map([1, 2, 3, 4, 5].map((id) => [id, { datasetId: id === 5 ? 2 : 1 }]))
  const config = { fields: [{ fieldId: 101 }], excludedChartIds: [3] }
  const layout = [
    source(1, config),
    source(2, { ...config, excludedChartIds: [] }),
    source(3, { ...config, stale: true }),
    source(4, null),
    source(5, { ...config, excludedChartIds: [] }),
  ]
  const current = [1, 2, 3, 4, 5, 99].map((id) => selected(id, east))
  const sources = (target: Id) => crossFiltersForChart(current, layout, charts, target).map((c) => c.sourceChartId)

  it('sends only what applies: same dataset, not itself, not excluded, on and not stopped', () => {
    expect(sources(1)).toEqual([2])
    expect(sources(2)).toEqual([1])
    expect(sources(3)).toEqual([2])
    expect(sources(4)).toEqual([1, 2])
    expect(sources(5)).toEqual([])
    expect(sources(99)).toEqual([])
    expect(crossFiltersForChart(current, layout, charts, 2)).toStrictEqual([{ sourceChartId: 1, selections: [east] }])
  })

  it('sends all but its own for "查看 SQL"', () => {
    expect(crossFiltersForSql(current, 3).map((c) => c.sourceChartId)).toEqual([1, 2, 4, 5, 99])
  })
})

describe('reconcileSelections (US-64)', () => {
  it('keeps only selections the new layout still allows', () => {
    const fields = [{ fieldId: 101, timeGrain: null }, { fieldId: 102, timeGrain: 'MONTH' }] as never
    const current = new Map(
      [selected(1, march, east), selected(2, east), selected(3, east), selected(4, east), selected(5, march)].map((s) => [
        s.sourceChartId,
        s,
      ]),
    )
    const next = reconcileSelections(current, [
      source(1, { fields, stale: false }),
      source(2, { fields, stale: true }),
      source(3, null),
      // 4 left the dashboard.
      source(5, { fields: [{ fieldId: 102, timeGrain: 'YEAR' }] }),
    ])
    expect([...next.keys()]).toEqual([1])
  })
})

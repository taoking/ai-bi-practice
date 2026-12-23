// Switching to and from a pivot table (PRD US-50, US-53).
import { describe, expect, it } from 'vitest'
import type { BarChartSpec, ChartSpec, PivotChartSpec, TableChartSpec } from '../../../api/types'
import { ordersDataset } from '../../../test/fixtures/datasets'
import { chartTypes } from '../../index'
import { pivotModule } from '../index'
import { PIVOT_DEFAULTS } from '../render'

const ctx = { fieldsOf: (id: number) => (id === 1 ? ordersDataset.fields : undefined) }
const SUM = { fieldId: 104, aggregation: 'SUM' as const }
const filters: ChartSpec['filters'] = [{ fieldId: 106, operator: 'EQ', values: [true] }]

const pivot: PivotChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'PIVOT',
  dimensions: [{ fieldId: 101 }, { fieldId: 108 }],
  series: [{ fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 106 }],
  measures: [SUM, { fieldId: 105, aggregation: 'AVG' }],
  filters,
  sorts: [106, 102, 101, 108].map((fieldId) => ({ fieldId, direction: 'DESC' as const })),
  limit: 500,
  options: { showSubtotals: false, pageSize: 50 },
}

const table: TableChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'TABLE',
  mode: 'AGGREGATE',
  dimensions: [101, 102, 103, 106, 108].map((fieldId) => ({ fieldId })),
  measures: [SUM],
}

describe('→ pivot table', () => {
  it('from a pivot table: a copy', () => {
    const { spec, dropped } = pivotModule.migrateFrom(pivot)
    expect(spec).toEqual(pivot)
    expect(spec).not.toBe(pivot)
    expect(dropped).toEqual([])
  })

  it('bar: X axis → rows, series → columns; sorts on measures are dropped; limit and options start over', () => {
    const bar: BarChartSpec = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'BAR',
      dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
      series: [{ fieldId: 101 }],
      measures: [SUM],
      filters,
      sorts: [
        { ...SUM, direction: 'DESC' },
        { fieldId: 101, direction: 'DESC' },
      ],
      limit: 20,
      options: { showLegend: false },
    }
    const { spec, dropped } = pivotModule.migrateFrom(bar)
    expect(spec).toEqual({
      specVersion: 1,
      datasetId: 1,
      chartType: 'PIVOT',
      dimensions: bar.dimensions,
      series: bar.series,
      measures: bar.measures,
      filters,
      sorts: [{ fieldId: 101, direction: 'DESC' }],
      options: PIVOT_DEFAULTS,
    })
    expect(dropped).toEqual(['sorts[0]'])
    expect(chartTypes.validate(spec, ctx)).toEqual([])
    spec.filters?.pop()
    expect(bar.filters).toHaveLength(1)
  })

  it('summary table: 3 dimensions → rows, the 4th and 5th → columns, the rest and extra measures dropped', () => {
    const { spec, dropped } = pivotModule.migrateFrom({
      ...table,
      dimensions: [...(table.dimensions ?? []), { fieldId: 105 }],
      measures: (['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'] as const).map((aggregation) => ({ fieldId: 104, aggregation })),
      sorts: [{ fieldId: 105, direction: 'ASC' }, { fieldId: 108, direction: 'DESC' }],
    })
    expect(spec.dimensions.map((d) => d.fieldId)).toEqual([101, 102, 103])
    expect(spec.series?.map((d) => d.fieldId)).toEqual([106, 108])
    expect(spec.measures).toHaveLength(5)
    expect(spec.sorts).toEqual([{ fieldId: 108, direction: 'DESC' }])
    expect(dropped).toEqual(['dimensions[5]', 'measures[5]', 'sorts[0]'])
    expect(chartTypes.validate(spec, ctx)).toEqual([])
  })

  it('keeps the first of two sorts on a dimension: a pivot table allows one (R12)', () => {
    const { spec, dropped } = pivotModule.migrateFrom({
      ...table,
      sorts: [{ fieldId: 101, direction: 'DESC' }, { fieldId: 101, direction: 'ASC' }],
    })
    expect(spec.sorts).toEqual([{ fieldId: 101, direction: 'DESC' }])
    expect(dropped).toEqual(['sorts[1]'])
  })

  it('detail table: the first column → rows, the other columns dropped', () => {
    const { spec, dropped } = pivotModule.migrateFrom({
      ...table,
      mode: 'DETAIL',
      columns: [{ fieldId: 101 }, { fieldId: 102 }],
      dimensions: [],
      measures: [],
      sorts: [{ fieldId: 101, direction: 'DESC' }, { fieldId: 102, direction: 'ASC' }],
    })
    expect(spec).toMatchObject({
      dimensions: [{ fieldId: 101 }],
      series: [],
      measures: [],
      sorts: [{ fieldId: 101, direction: 'DESC' }],
    })
    expect(dropped).toEqual(['columns[1]', 'sorts[1]'])
  })

  it('KPI card: the measure stays, rows are still to be added', () => {
    const { spec, dropped } = pivotModule.migrateFrom({ specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [SUM] })
    expect(spec).toMatchObject({ dimensions: [], series: [], measures: [SUM], filters: [], sorts: [] })
    expect(dropped).toEqual([])
    expect(chartTypes.validate(spec, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual(['dimensions CHANNEL_COUNT'])
  })
})

describe('pivot table →', () => {
  it('table: rows then columns become dimensions, the first 3 sorts stay', () => {
    const { spec, dropped } = chartTypes.migrate(pivot, 'TABLE')
    expect(spec.dimensions).toEqual([...pivot.dimensions, ...(pivot.series ?? [])])
    expect(spec.sorts).toEqual(pivot.sorts?.slice(0, 3))
    expect(dropped).toEqual(['sorts[3]'])
    expect(chartTypes.validate(spec, ctx)).toEqual([])
  })

  it.each(['BAR', 'LINE'] as const)('%s: first row and first column, and with a series one measure (R16)', (to) => {
    const { spec, dropped } = chartTypes.migrate(pivot, to)
    expect(spec).toMatchObject({ dimensions: [{ fieldId: 101 }], series: [{ fieldId: 102, timeGrain: 'MONTH' }], measures: [SUM] })
    expect(spec.sorts?.map((s) => s.fieldId)).toEqual([102, 101])
    expect(dropped).toEqual(['series[1]', 'dimensions[1]', 'measures[1]', 'sorts[0]', 'sorts[3]'])
    expect(chartTypes.validate(spec, ctx)).toEqual([])
  })

  it.each(['PIE', 'KPI'] as const)('%s: valid, without the pivot options and sorts', (to) => {
    const { spec } = chartTypes.migrate(pivot, to)
    expect(spec).not.toHaveProperty('sorts')
    expect(spec).not.toHaveProperty('limit')
    expect(spec.options).toEqual(chartTypes.get(to).defaultOptions())
    expect(chartTypes.validate(spec, ctx)).toEqual([])
  })
})

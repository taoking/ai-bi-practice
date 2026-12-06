// Switching between bar, line, table and KPI (US-50 "切换类型"): what each module's `migrateFrom`
// keeps and what it reports in `dropped`. Table-specific cases are in table/__tests__.
import { describe, expect, it } from 'vitest'
import type { BarChartSpec, ChartSpec, KpiChartSpec, LineChartSpec, PieChartSpec, TableChartSpec } from '../../api/types'
import type { SpecField, SpecValidationContext } from '../../spec/validate'
import { chartTypes } from '../index'

interface Fixture {
  maxRows: number
  datasets: { id: number; fields: SpecField[] }[]
}
const fixture = Object.values(
  import.meta.glob<Fixture>('../../../../docs/03-设计/spec-samples/dataset-fixture.json', { eager: true, import: 'default' }),
)[0]
const ctx: SpecValidationContext = {
  fieldsOf: (id) => fixture.datasets.find((d) => d.id === id)?.fields,
  maxRows: fixture.maxRows,
}

const filters: ChartSpec['filters'] = [{ fieldId: 106, operator: 'EQ', values: [true] }]

const bar: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
  series: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  filters,
  sorts: [
    { fieldId: 102, direction: 'ASC' },
    { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
  ],
  limit: 200,
  options: { orientation: 'HORIZONTAL', stacking: 'STACKED', showLegend: false, showLabels: true },
}

const line: LineChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'LINE',
  dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
  measures: [
    { fieldId: 104, aggregation: 'SUM' },
    { fieldId: 105, aggregation: 'AVG' },
  ],
  filters,
  options: { area: true, stacked: true, smooth: true, showPoints: false, showLegend: true },
}

const summary: TableChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'TABLE',
  mode: 'AGGREGATE',
  dimensions: [{ fieldId: 101 }, { fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 106 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  filters,
  sorts: [
    { fieldId: 106, direction: 'ASC' },
    { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
  ],
  options: { pageSize: 50 },
}

const detail: TableChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'TABLE',
  mode: 'DETAIL',
  columns: [{ fieldId: 101 }, { fieldId: 104 }],
  sorts: [{ fieldId: 101, direction: 'ASC' }],
  limit: 100,
}

const kpi: KpiChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'KPI',
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  filters,
  options: { target: 100000 },
}

const pie: PieChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'PIE',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  filters,
  limit: 50,
  options: { donut: true, showPercent: false },
}

describe('switching chart types (US-50)', () => {
  it.each([bar, line, kpi, pie])('$chartType → same type: kept as it is, a copy', (spec) => {
    const { spec: next, dropped } = chartTypes.migrate(spec, spec.chartType)
    expect(next).toEqual(spec)
    expect(next).not.toBe(spec)
    expect(dropped).toEqual([])
  })

  describe('→ bar / line', () => {
    it('line → bar: fields and filters carry over, limit back to the default (PR #120); showLegend too, other style options do not', () => {
      const { spec, dropped } = chartTypes.migrate({ ...line, limit: 300 }, 'BAR')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'BAR',
        dimensions: line.dimensions,
        series: [],
        measures: line.measures,
        filters,
        sorts: [],
        options: { orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false },
      })
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('bar → line: series and sorts carry over, showLegend: false stays', () => {
      const { spec, dropped } = chartTypes.migrate(bar, 'LINE')
      expect(spec).toMatchObject({ dimensions: bar.dimensions, series: bar.series, measures: bar.measures, sorts: bar.sorts })
      expect(spec).not.toHaveProperty('limit')
      expect(spec.options).toEqual({ area: false, stacked: false, smooth: false, showPoints: true, showLegend: false })
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('summary table → bar: 1st dimension is the X axis, 2nd the series (one measure), the rest dropped', () => {
      const { spec, dropped } = chartTypes.migrate(summary, 'BAR')
      expect(spec).toMatchObject({
        dimensions: [{ fieldId: 101 }],
        series: [{ fieldId: 102, timeGrain: 'MONTH' }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
        filters,
      })
      expect(spec).not.toHaveProperty('limit')
      expect(dropped).toEqual(['dimensions[2]', 'sorts[0]'])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('summary table with several measures → line: no series (R16), up to 5 measures', () => {
      const many: TableChartSpec = {
        ...summary,
        dimensions: [{ fieldId: 101 }, { fieldId: 106 }],
        measures: Array.from({ length: 6 }, () => ({ fieldId: 105, aggregation: 'SUM' as const })),
        sorts: [],
      }
      const { spec, dropped } = chartTypes.migrate(many, 'LINE')
      expect(spec.series).toEqual([])
      expect(spec.measures).toHaveLength(5)
      expect(dropped).toEqual(['dimensions[1]', 'measures[5]'])
    })

    it('detail table → bar: the first column becomes the X axis; no measure yet', () => {
      const { spec, dropped } = chartTypes.migrate(detail, 'BAR')
      expect(spec).toMatchObject({ dimensions: [{ fieldId: 101 }], series: [], measures: [], sorts: detail.sorts })
      expect(spec).not.toHaveProperty('limit')
      expect(dropped).toEqual(['columns[1]'])
      // Incomplete, as US-50 allows: the editor says what is missing.
      expect(chartTypes.validate(spec, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual(['measures CHANNEL_COUNT'])
    })

    it('KPI → line: the measure stays, the X axis is still to be added; the target is not carried', () => {
      const { spec, dropped } = chartTypes.migrate(kpi, 'LINE')
      expect(spec).toMatchObject({ dimensions: [], series: [], measures: kpi.measures, filters, sorts: [] })
      expect(spec.options).toEqual(chartTypes.get('LINE').defaultOptions())
      expect(dropped).toEqual([])
    })

    it('does not share arrays with the previous spec', () => {
      const { spec } = chartTypes.migrate(bar, 'LINE')
      spec.dimensions.push({ fieldId: 999 })
      spec.filters?.pop()
      expect(bar.dimensions).toHaveLength(1)
      expect(bar.filters).toHaveLength(1)
    })
  })

  describe('→ KPI', () => {
    it('bar → KPI: the measure and filters stay; X axis, series and sorts are dropped', () => {
      const { spec, dropped } = chartTypes.migrate(bar, 'KPI')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'KPI',
        measures: bar.measures,
        filters,
        options: { target: null },
      })
      expect(dropped).toEqual(['dimensions[0]', 'series[0]', 'sorts[0]', 'sorts[1]'])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('line with two measures → KPI: the first measure only', () => {
      const { spec, dropped } = chartTypes.migrate(line, 'KPI')
      expect(spec.measures).toEqual([{ fieldId: 104, aggregation: 'SUM' }])
      expect(dropped).toEqual(['measures[1]', 'dimensions[0]'])
    })

    it('detail table → KPI: columns are dropped, no measure yet', () => {
      const { spec, dropped } = chartTypes.migrate(detail, 'KPI')
      expect(spec.measures).toEqual([])
      expect(dropped).toEqual(['columns[0]', 'columns[1]', 'sorts[0]'])
    })
  })

  describe('direct cases (PR #120 review)', () => {
    it('KPI → bar: the measure and filters stay, nothing dropped; X axis still to add, no target, default limit', () => {
      const { spec, dropped } = chartTypes.migrate({ ...kpi, limit: 1 }, 'BAR')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'BAR',
        dimensions: [],
        series: [],
        measures: kpi.measures,
        filters,
        sorts: [],
        options: { orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false },
      })
      expect(dropped).toEqual([])
    })

    it('bar → table: X axis and series become dimensions, nothing dropped, style options and limit not carried', () => {
      const { spec, dropped } = chartTypes.migrate(bar, 'TABLE')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'TABLE',
        mode: 'AGGREGATE',
        columns: [],
        dimensions: [...bar.dimensions, ...(bar.series ?? [])],
        measures: bar.measures,
        filters,
        sorts: bar.sorts,
        options: { pageSize: 20 },
      })
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('line → table: both measures kept, nothing dropped', () => {
      const { spec, dropped } = chartTypes.migrate(line, 'TABLE')
      expect(spec).toMatchObject({ mode: 'AGGREGATE', dimensions: line.dimensions, measures: line.measures, filters, sorts: [] })
      expect(spec).not.toHaveProperty('limit')
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })
  })

  describe('→ table (summary), and back', () => {
    it('KPI → table → KPI keeps the measure; the target is a KPI option and does not survive', () => {
      const table = chartTypes.migrate(kpi, 'TABLE').spec
      const back = chartTypes.migrate(table, 'KPI')
      expect(back.spec).toEqual({ ...kpi, options: { target: null } })
      expect(back.dropped).toEqual([])
    })

    it('bar → table → bar gets the same fields back', () => {
      const table = chartTypes.migrate(bar, 'TABLE').spec
      const back = chartTypes.migrate(table, 'BAR').spec
      expect(back).toMatchObject({ dimensions: bar.dimensions, series: bar.series, measures: bar.measures, sorts: bar.sorts })
    })
  })

  describe('→ PIE and PIE → other types (US-46, US-50)', () => {
    it('bar → PIE: keeps 1st dimension, 1st measure, filters; drops series and sorts; resets limit and options', () => {
      const { spec, dropped } = chartTypes.migrate(bar, 'PIE')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'PIE',
        dimensions: bar.dimensions,
        measures: bar.measures,
        filters,
        options: { donut: false, showPercent: true },
      })
      expect(spec).not.toHaveProperty('limit')
      expect(dropped).toEqual(['series[0]', 'sorts[0]', 'sorts[1]'])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('line with two measures → PIE: keeps 1st dimension and 1st measure, drops 2nd measure', () => {
      const { spec, dropped } = chartTypes.migrate(line, 'PIE')
      expect(spec.dimensions).toEqual(line.dimensions)
      expect(spec.measures).toEqual([line.measures[0]])
      expect(dropped).toEqual(['measures[1]'])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('summary table → PIE: keeps 1st dimension and 1st measure, drops extra dimensions and sorts', () => {
      const { spec, dropped } = chartTypes.migrate(summary, 'PIE')
      expect(spec.dimensions).toEqual([{ fieldId: 101 }])
      expect(spec.measures).toEqual([{ fieldId: 104, aggregation: 'SUM' }])
      expect(dropped).toEqual(['dimensions[1]', 'dimensions[2]', 'sorts[0]', 'sorts[1]'])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('detail table → PIE: 1st column becomes dimension, rest dropped, no measure yet', () => {
      const { spec, dropped } = chartTypes.migrate(detail, 'PIE')
      expect(spec.dimensions).toEqual([{ fieldId: 101 }])
      expect(spec.measures).toEqual([])
      expect(dropped).toEqual(['columns[1]', 'sorts[0]'])
      expect(chartTypes.validate(spec, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual(['measures CHANNEL_COUNT'])
    })

    it('KPI → PIE: keeps measure and filters, dimension still missing', () => {
      const { spec, dropped } = chartTypes.migrate(kpi, 'PIE')
      expect(spec.dimensions).toEqual([])
      expect(spec.measures).toEqual(kpi.measures)
      expect(spec.filters).toEqual(filters)
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual(['dimensions CHANNEL_COUNT'])
    })

    it('PIE → BAR / LINE: keeps dimension, measure and filters; resets limit and options', () => {
      for (const target of ['BAR', 'LINE'] as const) {
        const { spec, dropped } = chartTypes.migrate(pie, target)
        expect(spec).toMatchObject({
          chartType: target,
          dimensions: pie.dimensions,
          series: [],
          measures: pie.measures,
          filters,
          sorts: [],
        })
        expect(spec).not.toHaveProperty('limit')
        expect(dropped).toEqual([])
        expect(chartTypes.validate(spec, ctx)).toEqual([])
      }
    })

    it('PIE → TABLE: enters AGGREGATE mode with dimension, measure and filters', () => {
      const { spec, dropped } = chartTypes.migrate(pie, 'TABLE')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'TABLE',
        mode: 'AGGREGATE',
        columns: [],
        dimensions: pie.dimensions,
        measures: pie.measures,
        filters,
        sorts: [],
        options: { pageSize: 20 },
      })
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('PIE → KPI: keeps measure and filters, drops dimension', () => {
      const { spec, dropped } = chartTypes.migrate(pie, 'KPI')
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'KPI',
        measures: pie.measures,
        filters,
        options: { target: null },
      })
      expect(dropped).toEqual(['dimensions[0]'])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })
  })
})

import { describe, expect, it } from 'vitest'
import type { BarChartSpec, ChartSpec, KpiChartSpec, TableChartSpec } from '../../../api/types'
import type { SpecField, SpecValidationContext } from '../../../spec/validate'
import { tableAggregate, tableDetailTruncated } from '../../../test/fixtures/queryResults'
import { chartTypes } from '../../index'
import { tableModule } from '../index'

interface Sample {
  spec: TableChartSpec
}
interface Fixture {
  maxRows: number
  datasets: { id: number; fields: SpecField[] }[]
}

const samples = import.meta.glob<Sample>('../../../../../docs/03-设计/spec-samples/valid/table-*.json', {
  eager: true,
  import: 'default',
})
const sample = (name: string): TableChartSpec => {
  const entry = Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))
  if (!entry) throw new Error(`no sample ${name}`)
  return structuredClone(entry[1].spec)
}
const fixture = Object.values(
  import.meta.glob<Fixture>('../../../../../docs/03-设计/spec-samples/dataset-fixture.json', {
    eager: true,
    import: 'default',
  }),
)[0]
const ctx: SpecValidationContext = {
  fieldsOf: (id) => fixture.datasets.find((d) => d.id === id)?.fields,
  maxRows: fixture.maxRows,
}

describe('table module (US-42)', () => {
  it('is registered under TABLE with its label and icon', () => {
    expect(chartTypes.get('TABLE')).toBe(tableModule)
    expect(tableModule.label).toBe('明细表')
    expect(tableModule.icon).toBeTypeOf('function')
  })

  it('defaults to 20 rows per page', () => {
    expect(tableModule.defaultOptions()).toEqual({ pageSize: 20 })
  })

  it('accepts both sample specs and reports R15 through the registry', () => {
    expect(chartTypes.validate(sample('table-aggregate'), ctx)).toEqual([])
    expect(chartTypes.validate(sample('table-detail'), ctx)).toEqual([])
    const empty = { ...sample('table-aggregate'), dimensions: [], measures: [], sorts: [] }
    expect(chartTypes.validate(empty, ctx).map((i) => `${i.path} ${i.reason}`)).toEqual(['dimensions CHANNEL_COUNT'])
  })

  describe('render', () => {
    it('summary mode: measure headers carry the aggregation, cells stay raw (snapshot)', () => {
      expect(chartTypes.render(sample('table-aggregate'), tableAggregate)).toMatchSnapshot()
    })

    it('detail mode: page size from the spec options (snapshot)', () => {
      const output = chartTypes.render(sample('table-detail'), tableDetailTruncated)
      expect(output).toMatchObject({ kind: 'table', pageSize: 50 })
      expect(output).toMatchSnapshot()
    })

    it('is pure: same input, same output, input untouched', () => {
      const spec = sample('table-aggregate')
      const before = structuredClone(tableAggregate)
      expect(tableModule.render(spec, tableAggregate)).toEqual(tableModule.render(spec, tableAggregate))
      expect(tableAggregate).toEqual(before)
    })
  })

  describe('migrateFrom', () => {
    const bar: BarChartSpec = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'BAR',
      dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
      series: [{ fieldId: 101 }],
      measures: [{ fieldId: 104, aggregation: 'SUM' }],
      filters: [{ fieldId: 106, operator: 'EQ', values: [true] }],
      sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
      limit: 200,
      options: { orientation: 'HORIZONTAL', stacking: 'STACKED', showLegend: true, showLabels: true },
    }

    it('keeps a table as it is', () => {
      const prev = sample('table-detail')
      const { spec, dropped } = tableModule.migrateFrom(prev)
      expect(spec).toEqual(prev)
      expect(spec).not.toBe(prev)
      expect(dropped).toEqual([])
    })

    it('bar → summary table: X axis and series become dimensions; filters and sorts carry over, limit back to the default', () => {
      const { spec, dropped } = tableModule.migrateFrom(bar)
      expect(spec).toEqual({
        specVersion: 1,
        datasetId: 1,
        chartType: 'TABLE',
        mode: 'AGGREGATE',
        columns: [],
        dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 101 }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        filters: [{ fieldId: 106, operator: 'EQ', values: [true] }],
        sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
        options: { pageSize: 20 },
      })
      expect(dropped).toEqual([])
      expect(chartTypes.validate(spec, ctx)).toEqual([])
    })

    it('kpi → summary table with its measure; no limit means the table default', () => {
      const kpi: KpiChartSpec = {
        specVersion: 1,
        datasetId: 1,
        chartType: 'KPI',
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        options: { target: 100 },
      }
      const { spec, dropped } = tableModule.migrateFrom(kpi)
      expect(spec).toMatchObject({ mode: 'AGGREGATE', dimensions: [], measures: kpi.measures, sorts: [] })
      expect(spec).not.toHaveProperty('limit')
      expect(dropped).toEqual([])
    })

    it('reports items beyond the summary limits and sorts on dropped items', () => {
      const many: ChartSpec = {
        ...bar,
        dimensions: Array.from({ length: 11 }, (_, i) => ({ fieldId: 200 + i })),
        series: [{ fieldId: 300 }],
        sorts: [{ fieldId: 300, direction: 'ASC' }, { fieldId: 200, direction: 'ASC' }],
      }
      const { spec, dropped } = tableModule.migrateFrom(many)
      expect(spec.dimensions).toHaveLength(10)
      expect(spec.sorts).toEqual([{ fieldId: 200, direction: 'ASC' }])
      expect(dropped).toEqual(['dimensions[10]', 'series[0]', 'sorts[0]'])
    })

    it('pivot → summary table: rows then columns become dimensions; only the first 3 sorts stay (US-50)', () => {
      const { spec, dropped } = tableModule.migrateFrom({
        specVersion: 1,
        datasetId: 1,
        chartType: 'PIVOT',
        dimensions: [{ fieldId: 101 }, { fieldId: 108 }],
        series: [{ fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 106 }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        sorts: [102, 101, 106, 108].map((fieldId) => ({ fieldId, direction: 'DESC' as const })),
        options: { showSubtotals: false, pageSize: 100 },
      })
      expect(spec).toMatchObject({
        mode: 'AGGREGATE',
        dimensions: [{ fieldId: 101 }, { fieldId: 108 }, { fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 106 }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        options: { pageSize: 20 },
      })
      expect(spec.sorts?.map((s) => s.fieldId)).toEqual([102, 101, 106])
      expect(dropped).toEqual(['sorts[3]'])
    })

    it('a spec with no fields yet becomes a detail table', () => {
      const { spec } = tableModule.migrateFrom({ ...bar, dimensions: [], series: [], measures: [], sorts: [] })
      expect(spec.mode).toBe('DETAIL')
    })

    it('does not share arrays with the previous spec', () => {
      const { spec } = tableModule.migrateFrom(bar)
      spec.dimensions?.push({ fieldId: 999 })
      spec.filters?.pop()
      expect(bar.dimensions).toHaveLength(1)
      expect(bar.filters).toHaveLength(1)
    })
  })
})

import { describe, expect, it, vi } from 'vitest'
import type { BarChartSpec, ChartSpec, KpiChartSpec, QueryResult } from '../../api/types'
import type { SpecValidationContext } from '../../spec/validate'
import { chartTypes, createChartTypeRegistry } from '../index'
import type { ChartTypeModule } from '../types'

const Icon = () => null

const result: QueryResult = { columns: [], rows: [], rowCount: 0, truncated: false, limit: 1000 }

const barSpec: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
}

function barModule(overrides: Partial<ChartTypeModule<BarChartSpec>> = {}): ChartTypeModule<BarChartSpec> {
  return {
    type: 'BAR',
    label: '柱状图',
    icon: Icon,
    channels: [
      { key: 'dimensions', label: 'X 轴', accepts: 'any', min: 1, max: 1 },
      { key: 'measures', label: '数值', accepts: 'any', min: 1, max: 5 },
      { key: 'series', label: '系列', accepts: 'dimension', min: 0, max: 1 },
    ],
    defaultOptions: () => ({ orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false }),
    styleOptions: [],
    validate: () => [],
    render: (spec) => ({ kind: 'echarts', option: { dataset: { source: [[spec.chartType]] } } }),
    migrateFrom: (prev) => ({
      spec: { ...barSpec, datasetId: prev.datasetId },
      dropped: [],
    }),
    ...overrides,
  }
}

function kpiModule(): ChartTypeModule<KpiChartSpec> {
  return {
    type: 'KPI',
    label: '指标卡',
    icon: Icon,
    channels: [{ key: 'measures', label: '指标', accepts: 'any', min: 1, max: 1 }],
    defaultOptions: () => ({ target: null }),
    styleOptions: [],
    validate: () => [],
    render: () => ({ kind: 'kpi', label: '金额（求和）', value: 42, dataType: 'DECIMAL' }),
    migrateFrom: (prev: ChartSpec) => ({
      spec: { specVersion: 1, datasetId: prev.datasetId, chartType: 'KPI', measures: [] },
      dropped: ['dimensions[0]'],
    }),
  }
}

const ctx: SpecValidationContext = {
  fieldsOf: (id) =>
    id === 1
      ? [
          { id: 101, dataType: 'STRING' },
          { id: 104, dataType: 'DECIMAL' },
        ]
      : undefined,
}

describe('chart type registry', () => {
  it('registers modules and gets them by type, with label and icon', () => {
    const registry = createChartTypeRegistry()
    const bar = barModule()
    registry.register(bar)
    registry.register(kpiModule())
    expect(registry.get('BAR')).toBe(bar)
    expect(registry.get('BAR').label).toBe('柱状图')
    expect(registry.get('BAR').icon).toBe(Icon)
    expect(registry.has('KPI')).toBe(true)
    expect(registry.list().map((m) => m.type)).toEqual(['BAR', 'KPI'])
  })

  it('throws when a type is registered twice', () => {
    const registry = createChartTypeRegistry()
    registry.register(barModule())
    expect(() => registry.register(barModule())).toThrow('图表类型已注册：BAR')
    expect(registry.list()).toHaveLength(1)
  })

  it('throws when getting a type that is not registered', () => {
    const registry = createChartTypeRegistry()
    expect(registry.has('PIE')).toBe(false)
    expect(() => registry.get('PIE')).toThrow('图表类型未注册：PIE')
    expect(() => registry.render({ ...barSpec }, result)).toThrow('图表类型未注册：BAR')
  })

  it('dispatches render and migrate to the module of the type', () => {
    const registry = createChartTypeRegistry()
    registry.register(barModule())
    registry.register(kpiModule())
    expect(registry.render(barSpec, result)).toEqual({
      kind: 'echarts',
      option: { dataset: { source: [['BAR']] } },
    })
    expect(registry.migrate(barSpec, 'KPI')).toEqual({
      spec: { specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [] },
      dropped: ['dimensions[0]'],
    })
  })

  it('validate: contract rules first, then the module checks for a spec that got that far', () => {
    const validate = vi.fn(() => [{ path: 'options', reason: 'INVALID_STRUCTURE' as const, message: 'x' }])
    const registry = createChartTypeRegistry()
    registry.register(barModule({ validate }))

    const wrongAgg = { ...barSpec, measures: [{ fieldId: 101, aggregation: 'SUM' }] }
    expect(registry.validate(wrongAgg, ctx).map((i) => i.reason)).toEqual([
      'AGGREGATION_NOT_ALLOWED',
      'INVALID_STRUCTURE',
    ])
    expect(validate).toHaveBeenCalledWith(wrongAgg, ctx.fieldsOf(1))

    validate.mockClear()
    expect(registry.validate({ ...barSpec, datasetId: 9 }, ctx).map((i) => i.reason)).toEqual(['DATASET_NOT_FOUND'])
    expect(validate).not.toHaveBeenCalled()
  })

  it('validate: a type that is not registered is reported like an unknown one', () => {
    const registry = createChartTypeRegistry()
    registry.register(barModule())
    expect(registry.validate({ ...barSpec, chartType: 'KPI' }, ctx)).toEqual([
      expect.objectContaining({ path: 'chartType', reason: 'INVALID_STRUCTURE' }),
    ])
  })

  it('the app registry holds all five built-in modules (including PIE), each once', () => {
    const types = chartTypes.list().map((m) => m.type)
    expect(types).toEqual(['BAR', 'LINE', 'TABLE', 'KPI', 'PIE', 'PIVOT'])
    expect(chartTypes.has('PIE')).toBe(true)
    expect(new Set(types).size).toBe(types.length)
  })
})

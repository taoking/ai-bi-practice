import { describe, expect, it } from 'vitest'
import type { KpiChartSpec, QueryResult } from '../../../api/types'
import { kpiTarget } from '../../../test/fixtures/queryResults'
import { chartTypes } from '../../index'
import { kpiModule } from '../index'

const spec: KpiChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'KPI',
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  options: { target: 100000 },
}
const withValue = (value: number | string | null): QueryResult => ({ ...kpiTarget, rows: [[value]] })

describe('KPI module (US-45)', () => {
  it('is registered under KPI, draws empty results itself', () => {
    expect(chartTypes.get('KPI')).toBe(kpiModule)
    expect(kpiModule.label).toBe('指标卡')
    expect(kpiModule.defaultOptions()).toEqual({ target: null })
    expect(kpiModule.drawsEmptyResult).toBe(true)
  })

  it('value, target and rate (snapshot)', () => {
    const output = kpiModule.render(spec, kpiTarget)
    expect(output).toEqual({ kind: 'kpi', label: '金额（求和）', value: 86543.21, dataType: 'DECIMAL', target: 100000, rate: 0.8654321 })
    expect(output).toMatchSnapshot()
  })

  it('no target: value only', () => {
    for (const options of [undefined, {}, { target: null }]) {
      const output = kpiModule.render({ ...spec, options }, kpiTarget)
      expect(output).toEqual({ kind: 'kpi', label: '金额（求和）', value: 86543.21, dataType: 'DECIMAL' })
    }
  })

  it('target 0 or no value: rate null ("—")', () => {
    expect(kpiModule.render({ ...spec, options: { target: 0 } }, kpiTarget)).toMatchObject({ target: 0, rate: null })
    expect(kpiModule.render(spec, withValue(null))).toMatchObject({ value: null, target: 100000, rate: null })
  })

  it('an empty result: value null', () => {
    expect(kpiModule.render(spec, { ...kpiTarget, rows: [], rowCount: 0 })).toMatchObject({ value: null, rate: null })
  })

  it('a non-numeric value (MIN of a date) is kept for display, with no rate', () => {
    const date: QueryResult = {
      ...kpiTarget,
      columns: [{ key: 'm0', kind: 'MEASURE', fieldId: 102, label: '下单日期', dataType: 'DATE', aggregation: 'MIN' }],
      rows: [['2026-01-01']],
    }
    expect(kpiModule.render(spec, date)).toEqual({
      kind: 'kpi',
      label: '下单日期（最小值）',
      value: '2026-01-01',
      dataType: 'DATE',
      target: 100000,
      rate: null,
    })
  })

  it('throws on a result without a measure column', () => {
    expect(() => kpiModule.render(spec, { ...kpiTarget, columns: [] })).toThrow()
  })
})

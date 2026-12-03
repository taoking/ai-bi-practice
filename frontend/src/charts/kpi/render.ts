// KPI spec + query result → the card's numbers (US-45). Pure (架构 §3.5); the card formats them.
// An empty result, or an empty value, is shown as "—" (产品决定, #101): `value` is `null`.
import type { KpiChartSpec, QueryResult } from '../../api/types'
import { columnLabel } from '../../utils/format'
import type { ChartRenderOutput } from '../types'

export function renderKpi(spec: KpiChartSpec, result: QueryResult): ChartRenderOutput {
  const index = result.columns.findIndex((c) => c.kind === 'MEASURE')
  if (index < 0) throw new Error('result has no measure column')
  const column = result.columns[index]
  const value = result.rows[0]?.[index] ?? null
  const output: ChartRenderOutput = { kind: 'kpi', label: columnLabel(column), value, dataType: column.dataType }

  const target = spec.options?.target
  if (typeof target === 'number') {
    output.target = target
    output.rate = target !== 0 && typeof value === 'number' ? value / target : null
  }
  return output
}

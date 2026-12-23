// Defaults the backend applies to a spec (openapi.yaml `Limit`, `ChartSpec`).
import type { ChartSpec, ChartType } from '../api/types'

/** Default of `BI_QUERY_MAX_ROWS` (架构 §4.1); the backend's value is the one that counts (R11). */
export const DEFAULT_MAX_ROWS = 10000

/** Row limit when the spec has no `limit`. */
export const DEFAULT_LIMIT: Readonly<Record<ChartType, number>> = {
  TABLE: 1000,
  BAR: 1000,
  LINE: 1000,
  PIE: 50,
  KPI: 1,
  // The contract default is the backend's `BI_QUERY_MAX_ROWS` itself; it counts (row, column) combinations.
  PIVOT: DEFAULT_MAX_ROWS,
}

/** Default row limit for `type` when the spec has no `limit`. */
export function defaultLimitOf(type: ChartType): number {
  return DEFAULT_LIMIT[type]
}

/** The row limit a query with this spec runs with. */
export function effectiveLimit(spec: ChartSpec): number {
  return spec.limit ?? defaultLimitOf(spec.chartType)
}

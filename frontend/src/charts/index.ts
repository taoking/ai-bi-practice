// Entry point for chart types: registers the built-in modules once and re-exports the registry.
// Code outside charts/ imports chart types only from here, never from registry.ts or charts/<type>/
// (eslint.config.js).
import { barModule } from './bar'
import { kpiModule } from './kpi'
import { lineModule } from './line'
import { chartTypes } from './registry'
import { tableModule } from './table'
import type { AnyChartTypeModule } from './types'

/**
 * Built-in modules, in type-picker order: bar, line, table, KPI (#101). Adding a chart type =
 * adding its module here (PIE in Sprint 4).
 */
const BUILT_IN: readonly AnyChartTypeModule[] = [barModule, lineModule, tableModule, kpiModule]

for (const module of BUILT_IN) chartTypes.register(module)

export { chartTypes, createChartTypeRegistry, type ChartTypeRegistry } from './registry'
export type * from './types'

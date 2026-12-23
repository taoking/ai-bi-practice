// Entry point for chart types: registers the built-in modules once and re-exports the registry.
// Code outside charts/ imports chart types only from here, never from registry.ts or charts/<type>/
// (eslint.config.js).
import { barModule } from './bar'
import { kpiModule } from './kpi'
import { lineModule } from './line'
import { pieModule } from './pie'
import { pivotModule } from './pivot'
import { chartTypes } from './registry'
import { tableModule } from './table'
import type { AnyChartTypeModule } from './types'

/**
 * Built-in modules, in type-picker order: bar, line, table, KPI, pie (#101, #185), pivot (#440).
 */
const BUILT_IN: readonly AnyChartTypeModule[] = [barModule, lineModule, tableModule, kpiModule, pieModule, pivotModule]

for (const module of BUILT_IN) chartTypes.register(module)

export { sameSelections, selectedPoints, type ChartPicker, type ChartPoint } from './crossFilter'
export { chartTypes, createChartTypeRegistry, type ChartTypeRegistry } from './registry'
export type * from './types'

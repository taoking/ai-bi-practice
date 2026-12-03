// Entry point for chart types: registers the built-in modules once and re-exports the registry.
// Code outside charts/ imports chart types only from here, never from registry.ts or charts/<type>/
// (eslint.config.js).
import { chartTypes } from './registry'
import { tableModule } from './table'
import type { AnyChartTypeModule } from './types'

/**
 * Built-in modules, in type-picker order. Adding a chart type = adding its module here (#101:
 * BAR, LINE, KPI; PIE in Sprint 4).
 */
const BUILT_IN: readonly AnyChartTypeModule[] = [tableModule]

for (const module of BUILT_IN) chartTypes.register(module)

export { chartTypes, createChartTypeRegistry, type ChartTypeRegistry } from './registry'
export type * from './types'

// Chart type registry (架构 §3.5, PRD US-41). Editors and renderers reach chart types only through
// this registry, imported from charts/index.ts (which registers the built-in modules; importing
// this file directly could see an empty registry). No `chartType === 'BAR'` branches outside the
// modules: eslint.config.js enforces both.
import type { ChartSpec, ChartType, CrossFilterSelection, Dimension, QueryResult } from '../api/types'
import { TABLE_MODES, type TableMode } from '../spec/rules'
import { checkSpec, type SpecField, type SpecIssue, type SpecValidationContext } from '../spec/validate'
import { clickableFields, selectedPoints, type ChartPicker } from './crossFilter'
import type { AnyChartTypeModule, ChartRenderOutput, ChartSpecOf, ChartTypeModule } from './types'

export interface ChartTypeRegistry {
  /** Adds a module. Throws when its type is already registered. */
  register(module: AnyChartTypeModule): void
  /** Whether a type is registered (i.e. can be used now). */
  has(type: ChartType): boolean
  /** The module of a type. Throws when the type is not registered. */
  get<T extends ChartType>(type: T): ChartTypeModule<ChartSpecOf<T>>
  /** All modules, in registration order (the order of the type picker). */
  list(): readonly AnyChartTypeModule[]
  /** `render` of the spec's chart type. */
  render(spec: ChartSpec, result: QueryResult): ChartRenderOutput
  /** `crossFilter` of the spec's type; `null` when the type cannot be clicked (US-64). */
  picker(spec: ChartSpec, result: QueryResult): ChartPicker | null
  /** The fields (with grain) a click on this chart can filter by; `[]`: it cannot be a source (US-64). */
  crossFilterFields(spec: ChartSpec, result: QueryResult): Dimension[]
  /** Whether the selected part is on the chart with this result (US-64: "当前图上没有这个值" if not). */
  showsSelection(spec: ChartSpec, result: QueryResult, selections: readonly CrossFilterSelection[]): boolean
  /** `migrateFrom` of the target type: switch `prev` to `to`. */
  migrate<T extends ChartType>(prev: ChartSpec, to: T): { spec: ChartSpecOf<T>; dropped: string[] }
  /** The modes of a type (from its channels' `modes`, in contract order); `[]` when it has none. */
  modes(type: ChartType): readonly TableMode[]
  /** `switchMode` of the spec's type; `null` when the type has no modes. */
  switchMode(
    spec: ChartSpec,
    mode: TableMode,
    fields: readonly SpecField[],
  ): { spec: ChartSpec; dropped: string[] } | null
  /**
   * The contract rules R1～R19 (unregistered types count as unknown, like the backend treats `PIE`
   * before Sprint 4), then the module's own checks once the spec is structurally valid and its
   * dataset exists.
   */
  validate(input: unknown, ctx: Omit<SpecValidationContext, 'isChartTypeAvailable'>): SpecIssue[]
}

export function createChartTypeRegistry(): ChartTypeRegistry {
  const modules = new Map<ChartType, AnyChartTypeModule>()

  const registry: ChartTypeRegistry = {
    register(module) {
      if (modules.has(module.type)) throw new Error(`图表类型已注册：${module.type}`)
      modules.set(module.type, module)
    },
    has: (type) => modules.has(type),
    get<T extends ChartType>(type: T) {
      const module = modules.get(type)
      if (!module) throw new Error(`图表类型未注册：${type}`)
      // The map is keyed by `module.type`, so the module for `type` handles `ChartSpecOf<T>`.
      return module as unknown as ChartTypeModule<ChartSpecOf<T>>
    },
    list: () => [...modules.values()],
    render: (spec, result) => registry.get(spec.chartType).render(spec, result),
    picker: (spec, result) => registry.get(spec.chartType).crossFilter?.(spec, result) ?? null,
    crossFilterFields: (spec, result) =>
      registry.get(spec.chartType).crossFilter ? clickableFields(result.columns) : [],
    showsSelection(spec, result, selections) {
      // Modules render (and pick from) a result with rows only.
      const picker = result.rows.length > 0 ? registry.picker(spec, result) : null
      return picker !== null && selectedPoints(picker, selections) !== null
    },
    migrate: (prev, to) => registry.get(to).migrateFrom(prev),
    modes(type) {
      const used = new Set(registry.get(type).channels.flatMap((c) => c.modes ?? []))
      return TABLE_MODES.filter((m) => used.has(m))
    },
    switchMode(spec, mode, fields) {
      // The module of `spec.chartType` handles that spec type (same reasoning as `get`).
      const module = registry.get(spec.chartType) as unknown as ChartTypeModule
      return module.switchMode ? module.switchMode(spec, mode, fields) : null
    },
    validate(input, ctx) {
      const { issues, spec, fields } = checkSpec(input, { ...ctx, isChartTypeAvailable: registry.has })
      if (!spec || !fields) return issues
      return [...issues, ...registry.get(spec.chartType).validate(spec, fields)]
    },
  }
  return registry
}

/** The app's registry; charts/index.ts fills it with the built-in modules. */
export const chartTypes = createChartTypeRegistry()

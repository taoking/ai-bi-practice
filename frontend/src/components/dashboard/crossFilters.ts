// Pure helpers for chart cross filtering on a dashboard (PRD US-64, 架构 §3.4; openapi.yaml
// `DashboardCrossFilter`, `DashboardChartDataRequest.crossFilters`). What a click on a chart stands
// for is decided by the chart types (charts/crossFilter.ts), not here.
import { isApiError } from '../../api/errors'
import type {
  ChartSpec,
  CrossFilterInput,
  CrossFilterSelection,
  DashboardChartDataRequest,
  DashboardChartSummary,
  DashboardCrossFilter,
  DashboardLayoutItem,
  Dimension,
  Id,
  QueryResult,
  ResultColumn,
} from '../../api/types'
import { formatCell } from '../../utils/format'
import { TIME_GRAIN_LABELS } from '../editor/fieldZoneState'
import { formatFilterOptionLabel } from './filters'

/** Contract maximum of `DashboardChartDataRequest.crossFilters`. */
export const MAX_CROSS_FILTER_SOURCES = 10

/** The spec and result a card is showing; they always belong together. */
export interface ChartFrame {
  spec: ChartSpec
  result: QueryResult
  /** Request that produced this result. Absent for unsaved cards. */
  request?: DashboardChartDataRequest
}

/** What is selected on one source chart. */
export interface ChartSelection {
  sourceChartId: Id
  selections: CrossFilterSelection[]
  /** The conditions as text ("区域 = 华东"), fixed at the click: the value may leave the chart later. */
  label: string
}

// ---- Configuration (`DashboardLayoutItem.crossFilter`) ----

/** Field and grain only: "no grain" is a missing key, in responses and requests alike. */
function cloneField(field: Dimension): Dimension {
  return { fieldId: field.fieldId, ...(field.timeGrain ? { timeGrain: field.timeGrain } : {}) }
}

export function cloneCrossFilter(config: DashboardCrossFilter): DashboardCrossFilter {
  return {
    fields: config.fields.map(cloneField),
    excludedChartIds: [...(config.excludedChartIds ?? [])],
    ...(config.stale ? { stale: true } : {}),
  }
}

function sameSet(a: readonly unknown[], b: readonly unknown[]): boolean {
  const left = new Set(a)
  const right = new Set(b)
  return left.size === right.size && [...left].every((v) => right.has(v))
}

const fieldKey = (field: Dimension): string => `${field.fieldId}:${field.timeGrain ?? ''}`

/** Same fields with the same grains, in any order (the contract's definition of "same"). */
export function sameFields(a: readonly Dimension[], b: readonly Dimension[]): boolean {
  return sameSet(a.map(fieldKey), b.map(fieldKey))
}

/** Same configuration for "有未保存的修改"; `stale` is computed by the backend and not compared. */
export function areCrossFiltersEqual(
  a: DashboardCrossFilter | null | undefined,
  b: DashboardCrossFilter | null | undefined,
): boolean {
  if (!a || !b) return !a && !b
  return sameFields(a.fields, b.fields) && sameSet(a.excludedChartIds ?? [], b.excludedChartIds ?? [])
}

/** Whether clicks on the chart filter others: turned on and not stopped by a change of its dimensions. */
export function isCrossFilterActive(
  config: DashboardCrossFilter | null | undefined,
): config is DashboardCrossFilter {
  return Boolean(config) && !config?.stale
}

/** "下单日期（按月）" */
export function describeField(field: Dimension, name: string | undefined): string {
  const grain = field.timeGrain ? `（${TIME_GRAIN_LABELS[field.timeGrain]}）` : ''
  return `${name ?? `字段 #${field.fieldId}`}${grain}`
}

// ---- Selections ----

function describeSelection(selection: CrossFilterSelection, columns: readonly ResultColumn[]): string {
  const column = columns.find(
    (c) =>
      (c.kind === 'DIMENSION' || c.kind === 'SERIES') &&
      c.fieldId === selection.fieldId &&
      (c.timeGrain ?? undefined) === (selection.timeGrain ?? undefined),
  )
  const name = column?.label ?? `字段 #${selection.fieldId}`
  if (selection.value === null) return `${name} 为空`
  const text =
    !column || column.dataType === 'STRING'
      ? formatFilterOptionLabel(selection.value)
      : formatCell(selection.value, column)
  return `${name} = ${text}`
}

/** "下单日期 = 2026-03，区域 = 华东", with the names and formats of the chart that was clicked. */
export function describeSelections(
  selections: readonly CrossFilterSelection[],
  columns: readonly ResultColumn[],
): string {
  return selections.map((s) => describeSelection(s, columns)).join('，')
}

const toInput = ({ sourceChartId, selections }: ChartSelection): CrossFilterInput => ({ sourceChartId, selections })

/** The selections to send with the data request of `target`: only those that apply to it. */
export function crossFiltersForChart(
  current: readonly ChartSelection[],
  layout: readonly DashboardLayoutItem[],
  charts: ReadonlyMap<Id, Pick<DashboardChartSummary, 'datasetId'>>,
  target: Id,
): CrossFilterInput[] {
  const datasetId = charts.get(target)?.datasetId
  if (datasetId === undefined || datasetId === null) return []
  return current
    .filter(({ sourceChartId }) => {
      if (sourceChartId === target || charts.get(sourceChartId)?.datasetId !== datasetId) return false
      const config = layout.find((item) => item.chartId === sourceChartId)?.crossFilter
      return isCrossFilterActive(config) && !(config.excludedChartIds ?? []).includes(target)
    })
    .map(toInput)
}

/** For "查看 SQL": every selection but the chart's own, whether it applies or not (US-94). */
export function crossFiltersForSql(current: readonly ChartSelection[], target: Id): CrossFilterInput[] {
  return current.filter((s) => s.sourceChartId !== target).map(toInput)
}

/**
 * Drops the selections a newly loaded or saved layout no longer allows: the source chart is gone, its
 * cross filter is off or stopped, or it was turned on again for other fields.
 */
export function reconcileSelections(
  current: ReadonlyMap<Id, ChartSelection>,
  layout: readonly DashboardLayoutItem[],
): Map<Id, ChartSelection> {
  const configs = new Map(layout.map((item) => [item.chartId, item.crossFilter]))
  return new Map(
    [...current].filter(([chartId, { selections }]) => {
      const config = configs.get(chartId)
      if (!isCrossFilterActive(config)) return false
      const allowed = new Set(config.fields.map(fieldKey))
      return selections.every((s) => allowed.has(fieldKey(s)))
    }),
  )
}

/**
 * The source charts of the `crossFilters` items a 400 of the data request points at (unknown chart,
 * field or value); `[]` when the error is about something else. `sent` is the request's list.
 */
export function rejectedCrossFilterSources(err: unknown, sent: readonly CrossFilterInput[]): Id[] {
  if (!isApiError(err) || err.status !== 400 || err.code !== 'VALIDATION_FAILED') return []
  const ids = new Set<Id>()
  for (const { field } of err.fieldErrors) {
    const index = /^crossFilters\[(\d+)\]/.exec(field)?.[1]
    const source = index === undefined ? undefined : sent[Number(index)]
    if (source) ids.add(source.sourceChartId)
  }
  return [...ids]
}

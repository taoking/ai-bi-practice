// The chart type module interface (架构 §3.5, PRD US-41). One module per chart type, in
// charts/<type>/; editors and renderers use them only through charts/registry.ts.
import type { EChartsOption } from 'echarts'
import type { Component } from 'vue'
import type { CellValue, ChartSpec, ChartType, DataType, QueryResult, ResultColumn } from '../api/types'
import type { ChannelKey, TableMode } from '../spec/rules'
import type { SpecField, SpecIssue } from '../spec/validate'

/** The spec type of one chart type, e.g. `ChartSpecOf<'BAR'>` = `BarChartSpec`. */
export type ChartSpecOf<T extends ChartType> = Extract<ChartSpec, { chartType: T }>

/** A field drop zone of the editor, i.e. one field list of the spec. */
export interface ChannelDef {
  key: ChannelKey
  /** Shown on the drop zone, e.g. "X 轴". */
  label: string
  /** What fields the zone takes: dimension-role, measure-role, or any field. */
  accepts: 'dimension' | 'measure' | 'any'
  /**
   * Field count, as in the contract's channel table (`spec/rules.ts` `CHANNEL_LIMITS`; for `TABLE`,
   * `TABLE_CHANNEL_LIMITS` of the modes the zone is shown in). charts/__tests__/channels.spec.ts
   * checks every registered module against those tables.
   */
  min: number
  max: number
  /** `TABLE` only: the modes the zone is shown in (columns in `DETAIL`, the others in `AGGREGATE`). Absent: always. */
  modes?: readonly TableMode[]
}

/** What `render` turns a spec and its query result into. */
export type ChartRenderOutput =
  | { kind: 'echarts'; option: EChartsOption }
  | {
      kind: 'table'
      /** The result's columns, `label` being the header text to show (e.g. "金额（求和）"). */
      columns: ResultColumn[]
      /** Raw cells, as in the result: the table formats them, and sorts them client-side (US-42). */
      rows: CellValue[][]
      /** Rows per page at first (`TableOptions.pageSize`): 20, 50 or 100. */
      pageSize: number
    }
  | {
      kind: 'kpi'
      /** The measure header, e.g. "金额（求和）". */
      label: string
      /** The measure's value, raw like a table cell (MIN / MAX of a date is a date); `null`: none. */
      value: CellValue
      /** How to format `value` (utils/format.ts `formatCell`). */
      dataType: DataType
      /** Only when the spec sets a target. */
      target?: number
      /** `value / target`, a fraction (0.865 = 86.5%); `null` when the target is 0 or there is no numeric value. */
      rate?: number | null
    }

export interface ChartTypeModule<S extends ChartSpec = ChartSpec> {
  type: S['chartType']
  /** Display name, e.g. "柱状图". */
  label: string
  icon: Component
  channels: readonly ChannelDef[]
  /** Style options of a new chart of this type (chart-type options from the contract, nothing ECharts-specific). */
  defaultOptions(): NonNullable<S['options']>
  /**
   * Checks beyond the contract rules R1～R19, which `spec/validate.ts` already covers. Called only
   * for a structurally valid spec whose dataset exists. Usually returns `[]`.
   */
  validate(spec: S, fields: readonly SpecField[]): SpecIssue[]
  /**
   * Spec + query result → what to draw. Pure: no DOM, no globals, same input → same output
   * (snapshot tests). Every ECharts tooltip / label formatter escapes values with `escapeHtml`.
   */
  render(spec: S, result: QueryResult): ChartRenderOutput
  /**
   * `true`: a result without rows goes to `render` too, and the chart shows it its own way (the
   * KPI card shows "—", US-45). Otherwise the container shows "没有数据" (US-47).
   */
  drawsEmptyResult?: boolean
  /** Switching chart type: carry over what fits from `prev`, list in `dropped` what did not. */
  migrateFrom(prev: ChartSpec): { spec: S; dropped: string[] }
}

/** Any registered module, whatever its type. */
export type AnyChartTypeModule = { [T in ChartType]: ChartTypeModule<ChartSpecOf<T>> }[ChartType]

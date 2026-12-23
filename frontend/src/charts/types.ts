// The chart type module interface (架构 §3.5, PRD US-41). One module per chart type, in
// charts/<type>/; editors and renderers use them only through charts/registry.ts.
import type { EChartsOption, SeriesOption } from 'echarts'
import type { Component } from 'vue'
import type { CellValue, ChartSpec, ChartType, DataType, QueryResult, ResultColumn } from '../api/types'
import type { ChannelKey, TableMode } from '../spec/rules'
import type { SpecField, SpecIssue } from '../spec/validate'
import type { ChartPicker, ChartPoint } from './crossFilter'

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

/** A value of a style option: what `options` of the contract holds. */
export type StyleOptionValue = string | number | boolean | null

/**
 * One style option of the editor's config panel (US-50, US-42～US-45): a property of the spec's
 * `options`, with how to edit it. The panel reads these from the module and has no per-type code.
 */
export type StyleOptionDef<O = Record<string, unknown>> = {
  key: keyof O & string
  /** Shown next to the control, e.g. "显示图例". */
  label: string
  /** Shown only while another option of the spec has this value (e.g. "堆叠" only for areas). */
  shownWhen?: { key: keyof O & string; value: StyleOptionValue }
} & (
  | { control: 'switch' }
  /** One of a few values (the contract's `enum`, or a boolean shown as two words). */
  | { control: 'choice'; choices: readonly { value: string | number | boolean; label: string }[] }
  /** A number, or `null` when cleared. */
  | { control: 'number'; placeholder?: string }
)

/**
 * Where a pivot row crosses a column combination: one raw value per measure (`null`: the value is
 * empty, "—"), or `'not-returned'`: there is a value, but its level was cut at the row limit
 * ("未返回", never shown as empty or 0).
 */
export type PivotCell = readonly CellValue[] | 'not-returned'

/** The cells of one line of a pivot table: a row, a subtotal, or the column totals. */
export interface PivotLine {
  /** By index in `PivotOutput.columns`. No entry: there is no data there, the cell stays blank. */
  cells: ReadonlyMap<number, PivotCell>
  /** The row total (rightmost column); `null`: nothing to show there. */
  total: PivotCell | null
}

export interface PivotRow extends PivotLine {
  /** The values of the row dimensions, outermost first. */
  keys: readonly CellValue[]
}

export interface PivotSubtotal extends PivotRow {
  /** How many row dimensions it is grouped by, from 1; same length as `keys`. */
  level: number
  /** Index in `PivotOutput.rows` of the last row of its group: the subtotal goes after it. */
  lastRow: number
}

/** A pivot table (US-53): raw values, laid out but not paged or formatted. */
export interface PivotOutput {
  kind: 'pivot'
  /** The result's columns by role, `label` being the header text to show. */
  rowDimensions: ResultColumn[]
  columnDimensions: ResultColumn[]
  measures: ResultColumn[]
  /**
   * The column combinations, in order: the values of the column dimensions, outermost first. Each
   * has one table column per measure. Without column dimensions: one combination without values.
   */
  columns: (readonly CellValue[])[]
  /** The finest level, in order; what paging counts. */
  rows: PivotRow[]
  /** In display order: by `lastRow`, the innermost group first. */
  subtotals: PivotSubtotal[]
  /** The bottom line; its `total` is the grand total. `null`: not shown. */
  columnTotals: PivotLine | null
  /** Whether there is a rightmost column of row totals. */
  hasRowTotals: boolean
  /** Rows per page at first (`PivotOptions.pageSize`): 20, 50 or 100. */
  pageSize: number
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
  | PivotOutput
  | {
      /** Data-level refusal to render (e.g. pie chart with negative measure values, US-46). */
      kind: 'error'
      message: string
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
   * The style options the editor offers, in panel order (US-50). Covers every property of the type's
   * `options` (charts/__tests__/styleOptions.spec.ts checks them against `SPEC_SHAPES`).
   */
  styleOptions: readonly StyleOptionDef<NonNullable<S['options']>>[]
  /**
   * `TABLE` only: switch the spec to another mode (the modes are those of `channels[].modes`),
   * moving what fits into the channels of that mode and listing in `dropped` what did not (same
   * paths as `migrateFrom`). Absent: the type has no modes.
   */
  switchMode?(spec: S, mode: TableMode, fields: readonly SpecField[]): { spec: S; dropped: string[] }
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
   * KPI card shows "—", US-45). Otherwise the container shows "没有数据" (US-47). A function decides
   * per result (a pivot table cut down to nothing by the row limit is not "没有数据", US-53).
   */
  drawsEmptyResult?: boolean | ((result: QueryResult) => boolean)
  /**
   * The notice above a truncated result (US-25), when its rows are not what the chart shows as rows.
   * Absent: "结果已截断，只显示前 N 行".
   */
  truncatedNotice?(result: QueryResult): string
  /**
   * What a click on the drawn `result` selects, to filter other charts by (US-64, CR-006). Absent:
   * the type cannot be clicked. `spec` and `result` are those `render` got.
   */
  crossFilter?(spec: S, result: QueryResult): ChartPicker
  /**
   * ECharts types with `crossFilter`: the series of `render`'s option as drawn while the chart can
   * be clicked, with the selected points standing out (`isSelected` `null`: none is). EChart.vue
   * merges the result into the chart, so every series property that depends on `isSelected` must be
   * set in both cases.
   */
  clickableSeries?(option: EChartsOption, isSelected: ((point: ChartPoint) => boolean) | null): SeriesOption[]
  /** Switching chart type: carry over what fits from `prev`, list in `dropped` what did not. */
  migrateFrom(prev: ChartSpec): { spec: S; dropped: string[] }
}

/** Any registered module, whatever its type. */
export type AnyChartTypeModule = { [T in ChartType]: ChartTypeModule<ChartSpecOf<T>> }[ChartType]

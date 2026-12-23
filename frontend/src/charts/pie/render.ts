// Pie / donut spec + query result → ECharts option (US-46). Pure (架构 §3.5).
// Slices are ordered by measure descending (null values last). Any negative measure value
// returns `{ kind: 'error', message: '饼图不支持负值' }` so ChartContainer shows the message
// without rendering ECharts.
import type {
  DefaultLabelFormatterCallbackParams,
  EChartsOption,
  PieSeriesOption,
  TooltipComponentFormatterCallbackParams,
} from 'echarts'
import type { CellValue, PieChartSpec, PieOptions, QueryResult, ResultColumn } from '../../api/types'
import { escapeHtml } from '../../utils/escapeHtml'
import { columnLabel, EMPTY_CELL, formatCell, formatNumber } from '../../utils/format'
import { DIMMED_ITEM, toSelections, type ChartPicker, type ChartPoint } from '../crossFilter'
import type { ChartRenderOutput } from '../types'

/** `PieOptions` defaults (openapi.yaml). */
export const PIE_DEFAULTS: Required<PieOptions> = {
  donut: false,
  showPercent: true,
}

// Reserve space for outside labels in half-width dashboard cards (#213).
const WIDE_MIN_WIDTH = 600

function radiusOption(donut: boolean, outer: string) {
  const radius: PieSeriesOption['radius'] = donut ? ['35%', outer] : outer
  return { series: [{ type: 'pie' as const, radius }] }
}

/** Shown when any slice has a negative measure value (PRD US-46). */
export const PIE_NEGATIVE_VALUE_MESSAGE = '饼图不支持负值'

function toValue(cell: CellValue | undefined): number | null {
  return typeof cell === 'number' && Number.isFinite(cell) ? cell : null
}

function valueText(value: unknown): string {
  return typeof value === 'number' && Number.isFinite(value) ? formatNumber(value) : EMPTY_CELL
}

function percentText(percent: unknown): string | null {
  return typeof percent === 'number' && Number.isFinite(percent) ? `${formatNumber(percent)}%` : null
}

/** Item tooltip: measure header, then slice color dot + escaped name, value and percentage. */
export function pieTooltip(params: TooltipComponentFormatterCallbackParams): string {
  const item = Array.isArray(params) ? params[0] : params
  if (!item) return ''
  const marker = typeof item.marker === 'string' ? item.marker : ''
  const header = escapeHtml(item.seriesName)
  const percent = percentText(item.percent)
  const suffix = percent === null ? '' : ` (${escapeHtml(percent)})`
  const line = `${marker}${escapeHtml(item.name)}：${escapeHtml(valueText(item.value))}${suffix}`
  return header ? `${header}<br/>${line}` : line
}

/** Plain-text slice label showing name and percentage (`showPercent: true`). */
export function pieLabel(params: DefaultLabelFormatterCallbackParams): string {
  const percent = percentText(params.percent)
  return percent === null ? params.name : `${params.name} ${percent}`
}

interface PieSlice {
  /** The raw dimension value. */
  key: CellValue
  value: number | null
}

/** The slices in drawing order: by measure descending, null values last (US-46). */
function pieSlices(result: QueryResult): { slices: PieSlice[]; dimColumn: ResultColumn; measureColumn: ResultColumn } {
  const dimIndex = result.columns.findIndex((c) => c.kind === 'DIMENSION')
  const measureIndex = result.columns.findIndex((c) => c.kind === 'MEASURE')
  if (dimIndex < 0 || measureIndex < 0) {
    throw new Error('result has no dimension or measure column')
  }
  const slices = result.rows.map((row): PieSlice => ({ key: row[dimIndex] ?? null, value: toValue(row[measureIndex]) }))
  // ES2019+ sort is stable for ties.
  slices.sort((a, b) => {
    if (a.value === b.value) return 0
    if (a.value === null) return 1
    if (b.value === null) return -1
    return b.value - a.value
  })
  return { slices, dimColumn: result.columns[dimIndex], measureColumn: result.columns[measureIndex] }
}

export function renderPie(spec: PieChartSpec, result: QueryResult): ChartRenderOutput {
  const { slices, dimColumn, measureColumn } = pieSlices(result)
  if (slices.some((s) => s.value !== null && s.value < 0)) {
    return { kind: 'error', message: PIE_NEGATIVE_VALUE_MESSAGE }
  }

  const options = { ...PIE_DEFAULTS, ...spec.options }
  const series: PieSeriesOption = {
    type: 'pie',
    name: columnLabel(measureColumn),
    center: ['50%', '55%'],
    data: slices.map((s) => {
      const name = formatCell(s.key, dimColumn)
      return s.value === null ? { name } : { name, value: s.value }
    }),
    // Keep outside labels readable in narrow cards (#213): wrap instead of the default
    // `truncate` (which left only "华..."), short label lines leave more width for text.
    avoidLabelOverlap: true,
    label: {
      show: options.showPercent,
      formatter: pieLabel,
      overflow: 'break',
      minMargin: 2,
    },
    labelLine: {
      show: options.showPercent,
      length: 8,
      length2: 8,
    },
  }

  return {
    kind: 'echarts',
    option: {
      legend: { show: true, type: 'scroll', top: 0 },
      tooltip: { trigger: 'item', confine: true, formatter: pieTooltip },
      series: [series],
      // ECharts merges media options on resize. Explicitly restore the narrow radius on shrink.
      media: [
        { query: { minWidth: WIDE_MIN_WIDTH }, option: radiusOption(options.donut, '70%') },
        { option: radiusOption(options.donut, '55%') },
      ],
    },
  }
}

/** A slice stands for its dimension value (US-64). */
export function piePicker(result: QueryResult): ChartPicker {
  const { slices, dimColumn } = pieSlices(result)
  return {
    pick(point) {
      if (point.kind !== 'mark') return null
      const slice = slices[point.dataIndex]
      // No value: the slice has no area.
      return slice && slice.value !== null ? toSelections([{ column: dimColumn, value: slice.key }]) : null
    },
    *points() {
      for (let dataIndex = 0; dataIndex < slices.length; dataIndex++) yield { kind: 'mark', seriesIndex: 0, dataIndex }
    },
  }
}

/** The slices while they can be clicked (US-64): the ones that are not selected fade. */
export function clickableSlices(option: EChartsOption, isSelected: ((point: ChartPoint) => boolean) | null): PieSeriesOption[] {
  const pies = option.series as (Omit<PieSeriesOption, 'data'> & { data: { name: string; value?: number }[] })[]
  if (!isSelected) return pies
  return pies.map((s, seriesIndex) => ({
    ...s,
    data: s.data.map((slice, dataIndex) =>
      isSelected({ kind: 'mark', seriesIndex, dataIndex }) ? slice : { ...slice, ...DIMMED_ITEM },
    ),
  }))
}

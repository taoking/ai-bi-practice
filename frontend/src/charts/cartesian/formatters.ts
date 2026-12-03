// ECharts formatters of the bar and line modules. Category and series names come from user
// databases, so everything that ends up in tooltip HTML goes through escapeHtml (架构 §3.5, PRD
// §2.10). Labels are drawn on the canvas, where escaping changes nothing for numbers, but they go
// the same way so that no formatter is left out.
import type { DefaultLabelFormatterCallbackParams, TooltipComponentFormatterCallbackParams } from 'echarts'
import { escapeHtml } from '../../utils/escapeHtml'
import { EMPTY_CELL, formatNumber } from '../../utils/format'

/** A data value for display: numbers per `formatNumber`, no value as "—". */
function valueText(value: unknown): string {
  return typeof value === 'number' && Number.isFinite(value) ? formatNumber(value) : EMPTY_CELL
}

/** Axis tooltip: the category, then one line per series (`marker` is ECharts' own color dot). */
export function axisTooltip(params: TooltipComponentFormatterCallbackParams): string {
  const items = Array.isArray(params) ? params : [params]
  if (items.length === 0) return ''
  const lines = items.map((p) => {
    const marker = typeof p.marker === 'string' ? p.marker : ''
    return `${marker}${escapeHtml(p.seriesName)}：${escapeHtml(valueText(p.value))}`
  })
  return [escapeHtml(items[0].name), ...lines].join('<br/>')
}

/** Value label on a bar or a line point. */
export function valueLabel(params: DefaultLabelFormatterCallbackParams): string {
  return escapeHtml(valueText(params.value))
}

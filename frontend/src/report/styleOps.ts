// Column widths, number format and alignment in the designer (PRD US-96, openapi.yaml `ReportColumnWidth`,
// `ReportCellStyle`). Defaults are left out of the template.
import type { ReportCellStyle, ReportNumberFormat, ReportTemplate, ReportTextAlign } from '../api/types'
import {
  cloneTemplate,
  columnLabel,
  compactNumberFormat,
  type CellCoord,
  type GridMutationResult,
} from './gridModel'
import { DEFAULT_DECIMAL_PLACES, DEFAULT_PERCENT_PLACES, MAX_COLUMN_WIDTH, MIN_COLUMN_WIDTH } from './styleLimits'

/** `null` sets the default back. */
export interface CellStylePatch {
  numberFormat?: ReportNumberFormat | null
  align?: ReportTextAlign | null
}

/** Set widths by column. Tolerates what a template shown read-only may have there. */
export function columnWidthsOf(template: ReportTemplate): ReadonlyMap<number, number> {
  const widths = new Map<number, number>()
  if (!Array.isArray(template?.columnWidths)) return widths
  for (const item of template.columnWidths) {
    if (Number.isInteger(item?.column) && typeof item.width === 'number' && item.width > 0) {
      widths.set(item.column, item.width)
    }
  }
  return widths
}

/** For all columns from `first` to `last`. `null`: the default width. */
export function setColumnWidth(
  template: ReportTemplate,
  first: number,
  last: number,
  width: number | null,
  selection: CellCoord,
): GridMutationResult {
  if (width !== null && !(Number.isInteger(width) && width >= MIN_COLUMN_WIDTH && width <= MAX_COLUMN_WIDTH)) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `${columnLabel(first)} 列的列宽应为 ${MIN_COLUMN_WIDTH}～${MAX_COLUMN_WIDTH} 像素的整数`,
    }
  }
  const next = cloneTemplate(template)
  const widths = (next.columnWidths ?? []).filter((w) => w.column < first || w.column > last)
  for (let column = first; width !== null && column <= last; column++) widths.push({ column, width })
  if (widths.length === 0) delete next.columnWidths
  else next.columnWidths = widths.sort((a, b) => a.column - b.column)
  return { template: next, selection, resetParents: [] }
}

export function updateCellStyle(template: ReportTemplate, coord: CellCoord, patch: CellStylePatch): GridMutationResult {
  const next = cloneTemplate(template)
  const cell = next.cells.find((c) => c.row === coord.row && c.column === coord.column)
  if (!cell) return { template, selection: coord, resetParents: [] }
  const style: ReportCellStyle = { ...cell.style }
  if (patch.numberFormat !== undefined) {
    const format = patch.numberFormat && compactNumberFormat(patch.numberFormat)
    if (format) style.numberFormat = format
    else delete style.numberFormat
  }
  if (patch.align !== undefined) {
    if (patch.align) style.align = patch.align
    else delete style.align
  }
  if (Object.keys(style).length > 0) cell.style = style
  else delete cell.style
  return { template: next, selection: coord, resetParents: [] }
}

/** The places a format shows, whether written down or not; `null` for formats without any setting. */
export function decimalPlacesOf(format: ReportNumberFormat | undefined): number | null {
  if (format?.type === 'DECIMAL') return format.decimals ?? DEFAULT_DECIMAL_PLACES
  if (format?.type === 'PERCENT') return format.decimals ?? DEFAULT_PERCENT_PLACES
  return null
}

/** As a pattern like the ones in Excel, e.g. `#,##0.00`, `0.0%`; empty for AUTO. */
export function numberFormatPattern(format: ReportNumberFormat | undefined): string {
  if (!format || format.type === 'AUTO') return ''
  const places = decimalPlacesOf(format) ?? 0
  const fraction = places > 0 ? `.${'0'.repeat(places)}` : ''
  if (format.type === 'PERCENT') return `0${fraction}%`
  return `${format.grouping === false ? '0' : '#,##0'}${fraction}`
}

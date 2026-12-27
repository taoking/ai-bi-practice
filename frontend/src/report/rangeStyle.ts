// Range operations on the visible anchors, including blank positions. Ranges include entire merged cells.
import type { ReportBorder, ReportBorders, ReportCellStyle, ReportTemplate } from '../api/types'
import { designGridRows, type DesignGridSlot } from './designGrid'
import { cellIdAllocator, cloneTemplate, MAX_CELLS, sortCellsByPosition, type CellCoord, type GridMutationResult } from './gridModel'
import type { GridRange } from './mergeOps'
import { BORDER_SIDES, isBorderStyle, isFontSize, isReportColor } from './styleLimits'

export type BorderTarget = keyof ReportBorders | 'all' | 'outside'
export interface RangeStylePatch {
  bold?: boolean
  italic?: boolean
  fontSize?: number | null
  color?: string | null
  backgroundColor?: string | null
  border?: { target: BorderTarget; line: ReportBorder | null }
}

export const DEFAULT_APPEARANCE: RangeStylePatch = {
  bold: false, italic: false, fontSize: null, color: null, backgroundColor: null,
  border: { target: 'all', line: null },
}

function selectedSlots(template: ReportTemplate, range: GridRange) {
  return designGridRows(template).slice(range.top - 1, range.bottom)
    .flatMap(({ slots }) => slots.filter(({ column }) => column >= range.left && column <= range.right))
}

export const BORDER_LABELS = { THIN: '细', MEDIUM: '中', THICK: '粗' }

/** Undefined is the default, null denotes a mixed selection. */
export function selectionStyle(template: ReportTemplate, range: GridRange) {
  const styles = selectedSlots(template, range).map(({ cell }) => cell?.style)
  function common<T>(get: (style: ReportCellStyle | undefined) => T): T | null {
    const first = get(styles[0])
    return styles.every((style) => get(style) === first) ? first : null
  }
  return {
    bold: common((s) => s?.bold === true),
    italic: common((s) => s?.italic === true),
    fontSize: common((s) => isFontSize(s?.fontSize) ? s.fontSize : undefined),
    color: common((s) => isReportColor(s?.color) ? s.color.toUpperCase() : undefined),
    backgroundColor: common((s) => isReportColor(s?.backgroundColor) ? s.backgroundColor.toUpperCase() : undefined),
    sides: BORDER_SIDES.map((side) => ({
      side,
      value: common((s) => {
        const line = s?.borders?.[side]
        if (!line || !isBorderStyle(line.style)) return undefined
        return `${BORDER_LABELS[line.style]} ${isReportColor(line.color) ? line.color.toUpperCase() : '#000000'}`
      }),
    })),
  }
}

function patchStyle(slot: DesignGridSlot, range: GridRange, patch: RangeStylePatch): ReportCellStyle {
  const style = { ...slot.cell?.style }
  for (const key of ['bold', 'italic'] as const) {
    if (patch[key]) style[key] = true
    else if (patch[key] === false) delete style[key]
  }
  if (patch.fontSize === null) delete style.fontSize
  else if (isFontSize(patch.fontSize)) style.fontSize = patch.fontSize
  for (const key of ['color', 'backgroundColor'] as const) {
    const value = patch[key]
    if (value === null) delete style[key]
    else if (isReportColor(value)) style[key] = value.toUpperCase()
  }
  if (patch.border) {
    const { target, line } = patch.border
    const borders = { ...style.borders }
    const outside = {
      top: slot.row === range.top,
      bottom: slot.row + slot.rowSpan - 1 === range.bottom,
      left: slot.column === range.left,
      right: slot.column + slot.columnSpan - 1 === range.right,
    }
    for (const side of BORDER_SIDES) {
      if (target !== 'all' && target !== side && !(target === 'outside' && outside[side])) continue
      if (!line) delete borders[side]
      else if (isBorderStyle(line.style) && (line.color === undefined || isReportColor(line.color))) {
        borders[side] = { style: line.style, ...(line.color ? { color: line.color.toUpperCase() } : {}) }
      }
    }
    if (Object.keys(borders).length) style.borders = borders
    else delete style.borders
  }
  return style
}

export function updateRangeStyle(
  template: ReportTemplate, selection: CellCoord, range: GridRange, patch: RangeStylePatch,
): GridMutationResult {
  const next = cloneTemplate(template)
  const newId = cellIdAllocator(next)
  for (const slot of selectedSlots(next, range)) {
    const style = patchStyle(slot, range, patch)
    if (!Object.keys(style).length) {
      if (slot.cell) delete slot.cell.style
    } else if (slot.cell) slot.cell.style = style
    else {
      if (next.cells.length >= MAX_CELLS) {
        return { template, selection, resetParents: [], blockedReason: `设置样式后格子数超过上限（最多 ${MAX_CELLS} 个），请缩小选区` }
      }
      next.cells.push({ id: newId(), row: slot.row, column: slot.column, content: { type: 'TEXT', text: '' }, style })
    }
  }
  next.cells = sortCellsByPosition(next.cells)
  return { template: next, selection, resetParents: [] }
}

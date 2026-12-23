// Pure 12-column dashboard grid layout helpers (PRD US-61, US-62; openapi.yaml DashboardLayoutItem;
// 数据模型 §5.2). All functions are pure and never mutate caller-owned arrays or items.
import type { DashboardLayoutItem } from '../../api/types'
import { areCrossFiltersEqual, cloneCrossFilter } from './crossFilters'

/** Contract bounds from openapi.yaml `DashboardLayoutItem` and `DashboardWriteFields.layout`. */
export const GRID_COLUMNS = 12
export const GRID_MIN_X = 0
export const GRID_MAX_X = 10
export const GRID_MIN_Y = 0
export const GRID_MAX_Y = 1000
export const GRID_MIN_W = 2
export const GRID_MAX_W = 12
export const GRID_MIN_H = 2
export const GRID_MAX_H = 24
export const GRID_MAX_ITEMS = 50

/** Default size when appending a new chart card (half row × 4 rows). */
export const DEFAULT_ITEM_W = 6
export const DEFAULT_ITEM_H = 4

/** Default visual sizing for DashboardGrid. */
export const DEFAULT_CELL_HEIGHT = 110
export const DEFAULT_GRID_MARGIN = 8

export type LayoutValidationCode =
  | 'MAX_ITEMS'
  | 'INVALID_CHART_ID'
  | 'DUPLICATE_CHART_ID'
  | 'INVALID_X'
  | 'INVALID_Y'
  | 'INVALID_W'
  | 'INVALID_H'
  | 'OUT_OF_BOUNDS'

export interface LayoutValidationError {
  /** Zero-based index in `layout`, or `-1` for collection-level errors (`MAX_ITEMS`). */
  index: number
  field: string
  code: LayoutValidationCode
  message: string
}

export interface GridItemSize {
  w?: number
  h?: number
}

export interface GridPosition {
  x: number
  y: number
  w: number
  h: number
}

export type AppendChartFailureReason = 'INVALID_CHART_ID' | 'DUPLICATE_CHART_ID' | 'MAX_ITEMS_EXCEEDED' | 'MAX_Y_EXCEEDED'

export type AppendChartResult =
  | { ok: true; item: DashboardLayoutItem; layout: DashboardLayoutItem[] }
  | { ok: false; reason: AppendChartFailureReason; message: string }

function clampInt(value: number, min: number, max: number): number {
  if (!Number.isFinite(value)) return min
  const rounded = Math.round(value)
  if (rounded < min) return min
  if (rounded > max) return max
  return rounded
}

function isPositiveInt(value: number): boolean {
  return Number.isInteger(value) && value >= 1
}

/** The `crossFilter` key of a copied item; left out when it is off, which means the same as `null`. */
function crossFilterOf(item: DashboardLayoutItem): Pick<DashboardLayoutItem, 'crossFilter'> {
  return item.crossFilter ? { crossFilter: cloneCrossFilter(item.crossFilter) } : {}
}

function cloneItem(item: DashboardLayoutItem): DashboardLayoutItem {
  return {
    chartId: item.chartId,
    x: item.x,
    y: item.y,
    w: item.w,
    h: item.h,
    ...crossFilterOf(item),
  }
}

/** Deep copy, so draft edits never reach the saved dashboard. */
export function cloneLayout(items: readonly DashboardLayoutItem[]): DashboardLayoutItem[] {
  return items.map(cloneItem)
}

/** Copies of `items` whose cross filters exclude only charts among them. */
function cloneWithinLayout(items: readonly DashboardLayoutItem[]): DashboardLayoutItem[] {
  const chartIds = new Set(items.map((item) => item.chartId))
  return items.map((item) => {
    const copy = cloneItem(item)
    if (!copy.crossFilter) return copy
    const { excludedChartIds = [] } = copy.crossFilter
    return {
      ...copy,
      crossFilter: { ...copy.crossFilter, excludedChartIds: excludedChartIds.filter((id) => chartIds.has(id)) },
    }
  })
}

/**
 * The layout as `PUT /api/dashboards/{id}` takes it: without the read-only `stale`, and with only
 * charts of this layout in `excludedChartIds` (the backend rejects others).
 */
export function layoutForSave(items: readonly DashboardLayoutItem[]): DashboardLayoutItem[] {
  return cloneWithinLayout(items).map((item) => {
    if (!item.crossFilter) return item
    const { fields, excludedChartIds } = item.crossFilter
    return { ...item, crossFilter: { fields, excludedChartIds } }
  })
}

/**
 * Clamp a single layout item into valid `DashboardLayoutItem` integer bounds:
 * `2 <= w <= 12`, `2 <= h <= 24`, `0 <= x <= 12 - w` (implies `0 <= x <= 10` and `x + w <= 12`),
 * and `0 <= y <= 1000`. `crossFilter` is kept as it is.
 */
export function clampLayoutItem(item: DashboardLayoutItem): DashboardLayoutItem {
  const w = clampInt(item.w, GRID_MIN_W, GRID_MAX_W)
  const h = clampInt(item.h, GRID_MIN_H, GRID_MAX_H)
  const x = clampInt(item.x, GRID_MIN_X, GRID_COLUMNS - w)
  const y = clampInt(item.y, GRID_MIN_Y, GRID_MAX_Y)
  return { chartId: item.chartId, x, y, w, h, ...crossFilterOf(item) }
}

/**
 * Validate a layout array against all `openapi.yaml` `DashboardLayoutItem` / `DashboardWriteFields`
 * constraints: max 50 items, positive unique `chartId`, integer bounds, and `x + w <= 12`.
 */
export function validateLayout(items: readonly DashboardLayoutItem[]): LayoutValidationError[] {
  const errors: LayoutValidationError[] = []

  if (items.length > GRID_MAX_ITEMS) {
    errors.push({
      index: -1,
      field: 'layout',
      code: 'MAX_ITEMS',
      message: `仪表盘最多包含 ${GRID_MAX_ITEMS} 张图表`,
    })
  }

  const seen = new Set<number>()
  items.forEach((item, index) => {
    if (!isPositiveInt(item.chartId)) {
      errors.push({
        index,
        field: `layout[${index}].chartId`,
        code: 'INVALID_CHART_ID',
        message: '图表 ID 必须为正整数',
      })
    } else if (seen.has(item.chartId)) {
      errors.push({
        index,
        field: `layout[${index}].chartId`,
        code: 'DUPLICATE_CHART_ID',
        message: `图表 ${item.chartId} 在仪表盘中重复出现`,
      })
    } else {
      seen.add(item.chartId)
    }

    const xValid = Number.isInteger(item.x) && item.x >= GRID_MIN_X && item.x <= GRID_MAX_X
    if (!xValid) {
      errors.push({
        index,
        field: `layout[${index}].x`,
        code: 'INVALID_X',
        message: `x 必须为 ${GRID_MIN_X}～${GRID_MAX_X} 的整数`,
      })
    }

    const yValid = Number.isInteger(item.y) && item.y >= GRID_MIN_Y && item.y <= GRID_MAX_Y
    if (!yValid) {
      errors.push({
        index,
        field: `layout[${index}].y`,
        code: 'INVALID_Y',
        message: `y 必须为 ${GRID_MIN_Y}～${GRID_MAX_Y} 的整数`,
      })
    }

    const wValid = Number.isInteger(item.w) && item.w >= GRID_MIN_W && item.w <= GRID_MAX_W
    if (!wValid) {
      errors.push({
        index,
        field: `layout[${index}].w`,
        code: 'INVALID_W',
        message: `宽度 w 必须为 ${GRID_MIN_W}～${GRID_MAX_W} 的整数`,
      })
    }

    const hValid = Number.isInteger(item.h) && item.h >= GRID_MIN_H && item.h <= GRID_MAX_H
    if (!hValid) {
      errors.push({
        index,
        field: `layout[${index}].h`,
        code: 'INVALID_H',
        message: `高度 h 必须为 ${GRID_MIN_H}～${GRID_MAX_H} 的整数`,
      })
    }

    if (xValid && wValid && item.x + item.w > GRID_COLUMNS) {
      errors.push({
        index,
        field: `layout[${index}]`,
        code: 'OUT_OF_BOUNDS',
        message: `图表块超出 ${GRID_COLUMNS} 列范围（x + w = ${item.x + item.w}）`,
      })
    }
  })

  return errors
}

/** True when `items` satisfies every `DashboardLayoutItem` and `DashboardWriteFields` constraint. */
export function isValidLayout(items: readonly DashboardLayoutItem[]): boolean {
  return validateLayout(items).length === 0
}

/**
 * Produce a sanitized defensive copy of a layout: drops invalid/duplicate `chartId`s,
 * caps length at 50, and clamps every item's geometry into contract bounds.
 */
export function normalizeLayout(items: readonly DashboardLayoutItem[]): DashboardLayoutItem[] {
  const result: DashboardLayoutItem[] = []
  const seen = new Set<number>()
  for (const item of items) {
    if (result.length >= GRID_MAX_ITEMS) break
    if (!isPositiveInt(item.chartId) || seen.has(item.chartId)) continue
    seen.add(item.chartId)
    result.push(clampLayoutItem(item))
  }
  return result
}

/**
 * Compute coordinates to append a new chart card below all existing cards (PRD US-62: 放到最下方).
 * Places at `x = 0`, `y = max(item.y + item.h)` (or `0` when empty). Returns `null` if the
 * resulting `y` would exceed `GRID_MAX_Y` (1000).
 */
export function computeAppendPosition(
  items: readonly DashboardLayoutItem[],
  size?: GridItemSize,
): GridPosition | null {
  const w = clampInt(size?.w ?? DEFAULT_ITEM_W, GRID_MIN_W, GRID_MAX_W)
  const h = clampInt(size?.h ?? DEFAULT_ITEM_H, GRID_MIN_H, GRID_MAX_H)
  if (items.length === 0) {
    return { x: 0, y: 0, w, h }
  }
  let bottomY = 0
  for (const item of items) {
    const safeY = Number.isFinite(item.y) ? Math.max(GRID_MIN_Y, Math.round(item.y)) : 0
    const safeH = clampInt(item.h, GRID_MIN_H, GRID_MAX_H)
    const endY = safeY + safeH
    if (endY > bottomY) bottomY = endY
  }
  if (bottomY > GRID_MAX_Y) return null
  return { x: 0, y: bottomY, w, h }
}

/**
 * Append a chart at the bottom of the layout while enforcing `chartId` uniqueness, max 50 items,
 * and `0 <= y <= 1000`. Returns a new layout array without mutating `items`.
 */
export function appendChartToLayout(
  items: readonly DashboardLayoutItem[],
  chartId: number,
  size?: GridItemSize,
): AppendChartResult {
  if (!isPositiveInt(chartId)) {
    return { ok: false, reason: 'INVALID_CHART_ID', message: '图表 ID 无效' }
  }
  if (items.some((item) => item.chartId === chartId)) {
    return { ok: false, reason: 'DUPLICATE_CHART_ID', message: '该图表已在仪表盘中，不能重复添加' }
  }
  if (items.length >= GRID_MAX_ITEMS) {
    return { ok: false, reason: 'MAX_ITEMS_EXCEEDED', message: `仪表盘最多添加 ${GRID_MAX_ITEMS} 张图表` }
  }
  const position = computeAppendPosition(items, size)
  if (!position) {
    return { ok: false, reason: 'MAX_Y_EXCEEDED', message: `仪表盘纵向位置已达上限（最大 ${GRID_MAX_Y} 行）` }
  }
  const item: DashboardLayoutItem = { chartId, ...position }
  return {
    ok: true,
    item,
    layout: [...items.map(cloneItem), item],
  }
}

/**
 * Return a new layout array with `chartId` removed (immutable), also from the `excludedChartIds` of the
 * other charts: added back, it is filtered by them again, as with the dashboard filters.
 */
export function removeChartFromLayout(
  items: readonly DashboardLayoutItem[],
  chartId: number,
): DashboardLayoutItem[] {
  return cloneWithinLayout(items.filter((item) => item.chartId !== chartId))
}

/** True when two layouts contain the same items in the same order, coordinates and cross filters. */
export function areLayoutsEqual(
  a: readonly DashboardLayoutItem[],
  b: readonly DashboardLayoutItem[],
): boolean {
  if (a.length !== b.length) return false
  for (let i = 0; i < a.length; i += 1) {
    const left = a[i]
    const right = b[i]
    if (
      left.chartId !== right.chartId ||
      left.x !== right.x ||
      left.y !== right.y ||
      left.w !== right.w ||
      left.h !== right.h ||
      !areCrossFiltersEqual(left.crossFilter, right.crossFilter)
    ) {
      return false
    }
  }
  return true
}

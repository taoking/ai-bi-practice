import { describe, expect, it } from 'vitest'
import type { DashboardCrossFilter, DashboardLayoutItem } from '../../../api/types'
import {
  appendChartToLayout,
  areLayoutsEqual,
  clampLayoutItem,
  cloneLayout,
  computeAppendPosition,
  DEFAULT_ITEM_H,
  DEFAULT_ITEM_W,
  GRID_MAX_ITEMS,
  isValidLayout,
  layoutForSave,
  normalizeLayout,
  removeChartFromLayout,
  validateLayout,
} from '../layout'

function makeItem(chartId: number, x = 0, y = 0, w = 6, h = 4): DashboardLayoutItem {
  return { chartId, x, y, w, h }
}

describe('dashboard layout helpers (US-61 / US-62)', () => {
  describe('validateLayout & isValidLayout', () => {
    it('accepts empty and valid boundary layouts', () => {
      expect(isValidLayout([])).toBe(true)
      expect(
        validateLayout([
          makeItem(1, 0, 0, 2, 2),
          makeItem(2, 10, 0, 2, 24),
          makeItem(3, 0, 1000, 12, 24),
        ]),
      ).toEqual([])
    })

    it('accepts up to 50 items and rejects 51 items', () => {
      const fifty = Array.from({ length: GRID_MAX_ITEMS }, (_, i) => makeItem(i + 1, 0, i * 2, 6, 2))
      expect(isValidLayout(fifty)).toBe(true)

      const fiftyOne = [...fifty, makeItem(51, 0, 100, 6, 2)]
      const errors = validateLayout(fiftyOne)
      expect(errors).toContainEqual(expect.objectContaining({ code: 'MAX_ITEMS', index: -1 }))
    })

    it('rejects duplicate and invalid chartId values', () => {
      const errors = validateLayout([
        makeItem(0, 0, 0, 6, 4),
        makeItem(1.5, 6, 0, 6, 4),
        makeItem(10, 0, 4, 6, 4),
        makeItem(10, 6, 4, 6, 4),
      ])
      expect(errors.map((e) => [e.index, e.code])).toEqual([
        [0, 'INVALID_CHART_ID'],
        [1, 'INVALID_CHART_ID'],
        [3, 'DUPLICATE_CHART_ID'],
      ])
    })

    it('enforces x, y, w, h integer bounds and x + w <= 12', () => {
      const errors = validateLayout([
        makeItem(1, -1, 0, 6, 4),
        makeItem(2, 11, 0, 2, 4),
        makeItem(3, 0, -1, 6, 4),
        makeItem(4, 0, 1001, 6, 4),
        makeItem(5, 0, 0, 1, 4),
        makeItem(6, 0, 0, 13, 4),
        makeItem(7, 0, 0, 6, 1),
        makeItem(8, 0, 0, 6, 25),
        makeItem(9, 8, 0, 6, 4),
        makeItem(10, 1.5, 2.5, 4.5, 3.5),
      ])

      expect(errors.map((e) => [e.index, e.code])).toEqual([
        [0, 'INVALID_X'],
        [1, 'INVALID_X'],
        [2, 'INVALID_Y'],
        [3, 'INVALID_Y'],
        [4, 'INVALID_W'],
        [5, 'INVALID_W'],
        [6, 'INVALID_H'],
        [7, 'INVALID_H'],
        [8, 'OUT_OF_BOUNDS'],
        [9, 'INVALID_X'],
        [9, 'INVALID_Y'],
        [9, 'INVALID_W'],
        [9, 'INVALID_H'],
      ])
    })
  })

  describe('clampLayoutItem & normalizeLayout', () => {
    it('clamps geometry into valid integer bounds without mutating input', () => {
      const raw = makeItem(7, 10, 1050, 8, 30)
      const clamped = clampLayoutItem(raw)
      expect(clamped).toEqual({ chartId: 7, x: 4, y: 1000, w: 8, h: 24 })
      expect(raw).toEqual({ chartId: 7, x: 10, y: 1050, w: 8, h: 30 })

      expect(clampLayoutItem(makeItem(8, -5, -10, 1, 0))).toEqual({
        chartId: 8,
        x: 0,
        y: 0,
        w: 2,
        h: 2,
      })

      expect(clampLayoutItem(makeItem(9, Number.NaN, Number.POSITIVE_INFINITY, 15, 2.6))).toEqual({
        chartId: 9,
        x: 0,
        y: 0,
        w: 12,
        h: 3,
      })
    })

    it('deduplicates chartId, drops invalid ids, clamps items, and caps at 50', () => {
      const input: DashboardLayoutItem[] = [
        makeItem(0, 0, 0, 6, 4),
        makeItem(1, 9, 0, 6, 4),
        makeItem(1, 0, 4, 6, 4),
        ...Array.from({ length: 55 }, (_, i) => makeItem(i + 2, 0, i * 2, 6, 2)),
      ]
      const normalized = normalizeLayout(input)
      expect(normalized).toHaveLength(GRID_MAX_ITEMS)
      expect(normalized[0]).toEqual({ chartId: 1, x: 6, y: 0, w: 6, h: 4 })
      expect(normalized[1].chartId).toBe(2)
      expect(isValidLayout(normalized)).toBe(true)
    })
  })

  describe('computeAppendPosition & appendChartToLayout', () => {
    it('places the first item at (0, 0) with default size 6×4', () => {
      expect(computeAppendPosition([])).toEqual({
        x: 0,
        y: 0,
        w: DEFAULT_ITEM_W,
        h: DEFAULT_ITEM_H,
      })
    })

    it('places subsequent items at x = 0 below the lowest existing card', () => {
      const existing = [
        makeItem(1, 0, 0, 6, 4),
        makeItem(2, 6, 2, 6, 5), // bottom = 7
        makeItem(3, 0, 4, 4, 2), // bottom = 6
      ]
      expect(computeAppendPosition(existing)).toEqual({ x: 0, y: 7, w: 6, h: 4 })
      expect(computeAppendPosition(existing, { w: 12, h: 6 })).toEqual({ x: 0, y: 7, w: 12, h: 6 })
      expect(computeAppendPosition(existing, { w: 1, h: 50 })).toEqual({ x: 0, y: 7, w: 2, h: 24 })
    })

    it('allows bottomY === 1000 and returns null when bottomY > 1000', () => {
      expect(computeAppendPosition([makeItem(1, 0, 996, 6, 4)])).toEqual({ x: 0, y: 1000, w: 6, h: 4 })
      expect(computeAppendPosition([makeItem(1, 0, 997, 6, 4)])).toBeNull()
    })

    it('appends immutably and rejects duplicate, invalid, full, or overflow layouts', () => {
      const base = [makeItem(10, 0, 0, 6, 4)]
      const added = appendChartToLayout(base, 20)
      expect(added.ok).toBe(true)
      if (added.ok) {
        expect(added.item).toEqual({ chartId: 20, x: 0, y: 4, w: 6, h: 4 })
        expect(added.layout).toHaveLength(2)
        expect(base).toHaveLength(1)
      }

      expect(appendChartToLayout(base, 10)).toMatchObject({ ok: false, reason: 'DUPLICATE_CHART_ID' })
      expect(appendChartToLayout(base, 0)).toMatchObject({ ok: false, reason: 'INVALID_CHART_ID' })

      const full = Array.from({ length: GRID_MAX_ITEMS }, (_, i) => makeItem(i + 1, 0, i * 2, 6, 2))
      expect(appendChartToLayout(full, 999)).toMatchObject({ ok: false, reason: 'MAX_ITEMS_EXCEEDED' })

      const tooTall = [makeItem(1, 0, 998, 6, 4)]
      expect(appendChartToLayout(tooTall, 2)).toMatchObject({ ok: false, reason: 'MAX_Y_EXCEEDED' })
    })
  })

  describe('removeChartFromLayout & areLayoutsEqual', () => {
    it('removes a chart immutably and preserves remaining order', () => {
      const base = [makeItem(1, 0, 0, 6, 4), makeItem(2, 6, 0, 6, 4), makeItem(3, 0, 4, 12, 4)]
      const next = removeChartFromLayout(base, 2)
      expect(next).toEqual([makeItem(1, 0, 0, 6, 4), makeItem(3, 0, 4, 12, 4)])
      expect(base).toHaveLength(3)
      expect(removeChartFromLayout(base, 999)).toEqual(base)
    })

    it('compares layouts accurately', () => {
      const a = [makeItem(1, 0, 0, 6, 4), makeItem(2, 6, 0, 6, 4)]
      expect(areLayoutsEqual(a, [makeItem(1, 0, 0, 6, 4), makeItem(2, 6, 0, 6, 4)])).toBe(true)
      expect(areLayoutsEqual(a, [makeItem(1, 0, 0, 8, 4), makeItem(2, 6, 0, 6, 4)])).toBe(false)
      expect(areLayoutsEqual(a, [makeItem(2, 6, 0, 6, 4), makeItem(1, 0, 0, 6, 4)])).toBe(false)
      expect(areLayoutsEqual(a, [makeItem(1, 0, 0, 6, 4)])).toBe(false)
    })
  })

  describe('crossFilter (US-64)', () => {
    /** As the backend sends it: `null` for "no grain", `stale` always there. */
    const fromBackend = {
      fields: [{ fieldId: 101, timeGrain: null }, { fieldId: 102, timeGrain: 'MONTH' }],
      excludedChartIds: [2],
      stale: false,
    } as unknown as DashboardCrossFilter
    const copy = { fields: [{ fieldId: 101 }, { fieldId: 102, timeGrain: 'MONTH' }], excludedChartIds: [2] }
    const source: DashboardLayoutItem = { ...makeItem(1), crossFilter: fromBackend }
    const other = makeItem(2, 6)

    it('survives every function that copies items', () => {
      expect(cloneLayout([source])[0].crossFilter).toEqual(copy)
      expect(clampLayoutItem({ ...source, x: 99 })).toEqual({ ...makeItem(1, 6), crossFilter: copy })
      expect(normalizeLayout([source])[0].crossFilter).toEqual(copy)
      expect(removeChartFromLayout([source, other, makeItem(3)], 3)[0].crossFilter).toEqual(copy)
      const appended = appendChartToLayout([source], 3)
      expect(appended.ok && appended.layout[0].crossFilter).toEqual(copy)
      const stopped = { ...source, crossFilter: { ...fromBackend, stale: true } }
      expect(cloneLayout([stopped])[0].crossFilter?.stale).toBe(true)
    })

    it('is copied deeply', () => {
      const [cloned] = cloneLayout([source])
      cloned.crossFilter!.fields.pop()
      cloned.crossFilter!.excludedChartIds!.push(3)
      expect(fromBackend.fields).toHaveLength(2)
      expect(fromBackend.excludedChartIds).toEqual([2])
    })

    it('counts as a change, except for `stale` and the order of fields and charts', () => {
      const withConfig = (crossFilter: DashboardCrossFilter | null) => [{ ...makeItem(1), crossFilter }]
      expect(areLayoutsEqual([source], cloneLayout([source]))).toBe(true)
      expect(areLayoutsEqual(withConfig(null), [makeItem(1)])).toBe(true)
      expect(areLayoutsEqual([source], withConfig(null))).toBe(false)
      expect(areLayoutsEqual([source], withConfig({ ...fromBackend, stale: true }))).toBe(true)
      expect(areLayoutsEqual([source], withConfig({ ...fromBackend, fields: [...fromBackend.fields].reverse() }))).toBe(true)
      expect(areLayoutsEqual([source], withConfig({ ...fromBackend, fields: [{ fieldId: 101 }] }))).toBe(false)
      expect(
        areLayoutsEqual([source], withConfig({ ...fromBackend, fields: [{ fieldId: 101 }, { fieldId: 102, timeGrain: 'YEAR' }] })),
      ).toBe(false)
      expect(areLayoutsEqual([source], withConfig({ ...fromBackend, excludedChartIds: [] }))).toBe(false)
    })

    it('no longer excludes a chart once that is removed, and keeps the rest of the settings', () => {
      const stopped = { ...source, crossFilter: { ...fromBackend, excludedChartIds: [2, 3], stale: true } }
      const [left] = removeChartFromLayout([stopped, other, makeItem(3)], 2)
      expect(left.crossFilter).toStrictEqual({ fields: copy.fields, excludedChartIds: [3], stale: true })
      expect(stopped.crossFilter.excludedChartIds).toEqual([2, 3])
    })

    it('is saved without `stale` and without excluded charts that left the layout', () => {
      const stopped = { ...source, crossFilter: { ...fromBackend, excludedChartIds: [2, 9], stale: true } }
      const [saved, savedOther] = layoutForSave([stopped, other])
      expect(saved.crossFilter).toStrictEqual({ fields: copy.fields, excludedChartIds: [2] })
      expect(savedOther).toStrictEqual(other)
    })
  })
})

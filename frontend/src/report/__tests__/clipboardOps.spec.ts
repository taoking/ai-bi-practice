import { describe, expect, it } from 'vitest'
import type { ReportCell, ReportTemplate } from '../../api/types'
import { changedParents, changedParentsText } from '../changedParents'
import { copyCells, pasteCells, plainText, reusesDependency } from '../clipboardOps'
import { createEmptyTemplate, findCellAt } from '../gridModel'
import { selectedRange } from '../mergeOps'

const a1 = { row: 1, column: 1 }
const a2 = { row: 2, column: 1 }
const b1 = { row: 1, column: 2 }
const group: ReportCell = {
  id: 'g', ...a1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's', fieldId: 1 },
}
const value: ReportCell = {
  id: 'v', ...b1, content: { type: 'VALUE', sourceId: 't', fieldId: 3 },
}
const formula: ReportCell = {
  id: 'f', row: 1, column: 3, content: { type: 'FORMULA', expression: ' {v} + 1 ' },
}

function make(...cells: ReportCell[]): ReportTemplate {
  return {
    ...createEmptyTemplate(3, 4), cells,
    sources: [
      { id: 's', name: '本月', datasetId: 1, filters: [] },
      { id: 't', name: '上月', datasetId: 2, filters: [], links: [{ cellId: 'g', fieldId: 2 }] },
    ],
  }
}

function paste(...args: Parameters<typeof pasteCells>) {
  const outcome = pasteCells(...args)
  if ('error' in outcome) throw new Error(outcome.error)
  return { ...outcome, next: outcome.result.template, message: outcome.warnings.join('。') }
}

describe('copy and paste in the designer', () => {
  it('expands a partly selected merge, grows the grid and copies style but not column widths or page settings', () => {
    const t = make({ ...group, columnSpan: 2, style: { align: 'CENTER' } })
    t.columnWidths = [{ column: 1, width: 200 }]
    t.page = { paper: 'A3' }
    const original = structuredClone(t)
    const block = copyCells(t, selectedRange(t, b1, { row: 2, column: 3 }))
    expect(plainText(block, () => '城市')).toBe('城市\t\t\n\t\t')
    const { next, end } = paste(t, { row: 3, column: 4 }, block)
    expect(end).toEqual({ row: 4, column: 6 })
    expect(next).toMatchObject({ rowCount: 4, columnCount: 6, columnWidths: t.columnWidths, page: t.page })
    expect(next.cells[1]).toMatchObject({ ...t.cells[0], id: expect.any(String), row: 3, column: 4 })
    expect(next.cells[1].id).not.toBe(group.id)
    expect(next.sources).toEqual(t.sources)
    expect(t).toEqual(original)
  })

  it('remaps explicit internal parents, keeps external ones, duplicates used links and never shifts a formula', () => {
    const t = make(group, {
      ...value, leftParent: { mode: 'CELL', cellId: 'g' }, upParent: { mode: 'CELL', cellId: 'external' },
    }, formula, { ...group, id: 'external', row: 3, column: 4, expand: 'RIGHT' })
    const { next, message } = paste(t, a2, copyCells(t, selectedRange(t, a1, formula)))
    const id = findCellAt(next, 2, 1)!.id
    expect(findCellAt(next, 2, 2)).toMatchObject({ leftParent: { cellId: id }, upParent: { cellId: 'external' } })
    expect(next.sources[1].links).toEqual([{ cellId: 'g', fieldId: 2 }, { cellId: id, fieldId: 2 }])
    expect(findCellAt(next, 2, 3)?.content).toEqual(formula.content)
    expect(message).toBe('1 个公式仍引用原来的格子')
  })

  it('replaces even with empty positions and lists lost links, references and explicit resets only once', () => {
    const t = make(group, value, formula, { ...value, ...a2, id: 'child', leftParent: { mode: 'CELL', cellId: 'g' } })
    const block = copyCells(t, selectedRange(t, { row: 3, column: 1 }, { row: 3, column: 2 }))
    const { next, message } = paste(t, a1, block)
    expect(next.sources[1].links).toBeUndefined()
    expect(next.cells).toEqual([formula, { ...t.cells[3], leftParent: { mode: 'AUTO' } }])
    expect(message).toContain('覆盖 A1:B1')
    expect(message).toContain('「上月」对上 A1 的关联')
    expect(message).toContain('对 B1 的引用失效')
    expect(message.match(/A2 的左父格/g)).toHaveLength(1)
  })

  it('catches an overwritten reference in the pasted formula itself and avoids recycling its target ID', () => {
    const t = make({ ...value, id: 'c-1' }, { ...formula, content: { type: 'FORMULA', expression: '{c-1}' } })
    const block = copyCells(t, selectedRange(t, formula))
    const { message } = paste(t, b1, block)
    expect(message).toContain('B1 的公式引用将失效')
    const { next } = paste(make(), a1, block)
    expect(next.cells[0].id).not.toBe('c-1')
  })

  it('detects regenerated IDs that would silently retarget the clipboard after deletion', () => {
    const t = make(value, formula)
    const block = copyCells(t, selectedRange(t, formula))
    expect(reusesDependency(t, make(), block)).toBe(false)
    expect(reusesDependency(make(), make({ ...value, ...a2 }), block)).toBe(true)
    expect(reusesDependency(make(), make({ ...value, id: 'other' }), block)).toBe(false)
  })

  it('detects restored external parent, linked source and parameter IDs, but remaps internal parents', () => {
    const t = make(group, { ...value, leftParent: { mode: 'CELL', cellId: 'g' } }, {
      id: 'text', ...a2, content: { type: 'TEXT', text: '', parts: [{ type: 'PARAMETER', parameterId: 'p1' }] },
    })
    t.parameters = [{ id: 'p1', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING', required: false }]
    const child = copyCells(t, selectedRange(t, b1))
    const both = copyCells(t, selectedRange(t, a1, b1))
    const withoutGroup = { ...t, cells: t.cells.slice(1) }
    expect(reusesDependency(withoutGroup, t, child)).toBe(true)
    expect(reusesDependency(withoutGroup, t, both)).toBe(false)
    expect(reusesDependency({ ...t, sources: [t.sources[0]] }, t, both)).toBe(true)
    expect(reusesDependency({ ...t, parameters: [] }, t, copyCells(t, selectedRange(t, a2)))).toBe(true)
  })

  it('resets a copied explicit parent deleted after copying', () => {
    const t = make(group, { ...value, leftParent: { mode: 'CELL', cellId: 'g' } })
    const { next, message } = paste(make(), a2, copyCells(t, selectedRange(t, b1)))
    expect(next.cells[0].leftParent).toEqual({ mode: 'AUTO' })
    expect(message).toContain('A2 的左父格从 A1 改回自动')
  })

  it('warns of a new parent for an existing cell and a different parent for a copied cell', () => {
    const t = make(group, value, { ...value, id: 'v2', row: 2 })
    expect(paste(t, a2, copyCells(t, selectedRange(t, group))).message).toBe('B2 的左父格从 无 变成 A2')
    expect(paste(t, a2, copyCells(t, selectedRange(t, value))).message).toBe('A2 的左父格从 A1 变成 无')
    const start = make({ ...value, row: 2 })
    const up = { ...group, ...b1, expand: 'RIGHT' as const }
    expect(changedParents(start, make(up, ...start.cells))).toEqual(['B2 的上父格从 无 变成 B1'])
    expect(changedParentsText(Array.from({ length: 9 }, (_, i) => String(i)))).toBe('0；1；2；3；4；5；6；7 等 9 个')
  })

  it('rejects partial merges and overflow of any limit without truncation', () => {
    const t = make(group, value)
    const block = copyCells(t, selectedRange(t, group, value))
    expect(pasteCells(make({ ...group, columnSpan: 3 }), a1, block)).toEqual({ error: expect.stringContaining('合并') })
    for (const pos of [{ row: 201, column: 1 }, { row: 1, column: 50 }]) {
      expect(pasteCells(t, pos, block)).toEqual({ error: expect.stringContaining('200 行') })
    }
    const full = createEmptyTemplate(200, 50)
    full.cells = Array.from({ length: 2000 }, (_, i) => ({
      id: String(i), row: 1 + Math.floor(i / 50), column: 1 + i % 50, content: { type: 'TEXT', text: 'a' },
    }))
    expect(pasteCells(full, { row: 41, column: 1 }, copyCells(full, selectedRange(full, a1))))
      .toEqual({ error: expect.stringContaining('2000') })
    t.sources[1].links!.push(...Array.from({ length: 19 }, (_, i) => ({ cellId: String(i), fieldId: 2 })))
    expect(pasteCells(t, a2, block)).toEqual({ error: expect.stringContaining('20 条') })
    expect(paste(t, a1, block).next.sources[1].links).toHaveLength(20)
  })
})

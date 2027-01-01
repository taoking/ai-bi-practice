import type { ReportCell, ReportTemplate } from '../api/types'
import { changedParents, changedParentsText } from './changedParents'
import { MAX_TEMPLATE_CONDITIONS, totalConditions } from './conditionLimits'
import { formulaReferences } from './formula/parser'
import {
  cellIdAllocator, cellLabel, formulaOf, MAX_CELLS, MAX_COLUMNS, MAX_ROWS, PARENT_LABELS,
  resetDanglingParents, sortCellsByPosition, type CellCoord, type GridMutationResult,
} from './gridModel'
import { isGroupCell, linksOf, lostLinks, lostLinksText, withoutLinks } from './lostLinks'
import { lostReferences, lostReferencesText } from './lostReferences'
import { cellsIn, rangeLabel, selectedRange, type GridRange } from './mergeOps'
import { MAX_SOURCE_LINKS } from './sourceLimits'
import { isBoundContent } from './templateOps'
import { textPartsOf } from './textParts'

export const CELLS_MIME = 'application/x-aibi-report-cells'

export interface CellBlock {
  original: ReportTemplate
  range: GridRange
  cells: ReportCell[]
}

export function copyCells(original: ReportTemplate, range: GridRange): CellBlock {
  return { original, range, cells: cellsIn(original, range) }
}

// Generated IDs can be allocated again after a deletion. An old reference must never start reading a different cell.
export function reusesDependency(before: ReportTemplate, next: ReportTemplate, block: CellBlock): boolean {
  function added(old: { id: string }[], current: { id: string }[]) {
    const known = new Set(old.map((x) => x.id))
    return new Set(current.filter((x) => !known.has(x.id)).map((x) => x.id))
  }
  const cells = added(before.cells, next.cells)
  const sources = added(before.sources, next.sources)
  const parameters = added(before.parameters ?? [], next.parameters ?? [])
  if (!cells.size && !sources.size && !parameters.size) return false
  const copied = new Set(block.cells.map((c) => c.id))
  return block.cells.some((cell) => {
    if (isBoundContent(cell.content) && sources.has(cell.content.sourceId)) return true
    if (textPartsOf(cell.content).some((p) => p.type === 'PARAMETER' && parameters.has(p.parameterId))) return true
    if (formulaReferences(formulaOf(cell) ?? '').some((r) => cells.has(r.cellId))) return true
    return [cell.leftParent, cell.upParent].some((p) => p?.cellId && !copied.has(p.cellId) && cells.has(p.cellId))
  })
}

export function plainText(block: CellBlock, display: (cell: ReportCell) => string): string {
  const { top, bottom, left, right } = block.range
  const lines = Array.from({ length: bottom - top + 1 }, () => Array<string>(right - left + 1).fill(''))
  for (const cell of block.cells) lines[cell.row - top][cell.column - left] = display(cell)
  return lines.map((row) => row.join('\t')).join('\n')
}

type PasteResult = { error: string } | { result: GridMutationResult; end: CellCoord; warnings: string[] }

export function pasteCells(before: ReportTemplate, start: CellCoord, block: CellBlock): PasteResult {
  const { original, range, cells } = block
  const end = { row: start.row + range.bottom - range.top, column: start.column + range.right - range.left }
  if (end.row > MAX_ROWS || end.column > MAX_COLUMNS) {
    return { error: `粘贴范围超过上限（最多 ${MAX_ROWS} 行、${MAX_COLUMNS} 列）` }
  }
  const target = selectedRange(before, start, end)
  if (target.top !== start.row || target.left !== start.column || target.bottom !== end.row || target.right !== end.column) {
    return { error: '粘贴范围只覆盖合并格的一部分，请先拆分或换一个位置' }
  }
  const overwritten = cellsIn(before, target)
  if (before.cells.length - overwritten.length + cells.length > MAX_CELLS) {
    return { error: `粘贴后非空格子数超过上限（最多 ${MAX_CELLS} 个）` }
  }

  if (totalConditions(before.cells) - totalConditions(overwritten) + totalConditions(cells) > MAX_TEMPLATE_CONDITIONS) {
    return { error: `粘贴后条件格式超过上限（整份报表最多 ${MAX_TEMPLATE_CONDITIONS} 条）` }
  }

  const used = new Set(cells.flatMap(({ content }) => isBoundContent(content) ? [content.sourceId] : []))
  for (const id of used) {
    const source = before.sources.find((s) => s.id === id)
    if (!source || source.datasetId !== original.sources.find((s) => s.id === id)?.datasetId) {
      return { error: '复制的格子使用的来源已删除或换了数据集，请重新复制' }
    }
  }
  const parameters = new Set(before.parameters?.map((p) => p.id))
  if (cells.some((c) => textPartsOf(c.content).some((p) => p.type === 'PARAMETER' && !parameters.has(p.parameterId)))) {
    return { error: '复制的格子使用的参数已删除，请重新复制' }
  }

  // Reserve the IDs in the clipboard too, including references whose targets have since been deleted.
  const allocate = cellIdAllocator({ ...before, cells: [...before.cells, ...original.cells] })
  const ids = new Map(cells.map((cell) => [cell.id, allocate()]))
  const pasted = cells.map((cell) => {
    const copy = {
      ...cell, id: ids.get(cell.id)!,
      row: start.row + cell.row - range.top, column: start.column + cell.column - range.left,
    }
    for (const key of ['leftParent', 'upParent'] as const) {
      const parent = cell[key]
      if (parent?.mode === 'CELL' && parent.cellId && ids.has(parent.cellId)) {
        copy[key] = { mode: 'CELL', cellId: ids.get(parent.cellId) }
      }
    }
    return copy
  })
  const removed = new Map(overwritten.map((c) => [c.id, { label: cellLabel(c.row, c.column) }]))
  const kept = before.cells.filter((c) => !removed.has(c.id))
  const remaining = new Set(kept.map((c) => c.id))
  for (const c of original.cells) {
    if (!remaining.has(c.id) && !removed.has(c.id)) removed.set(c.id, { label: cellLabel(c.row, c.column) })
  }
  const reset = resetDanglingParents([...kept, ...pasted], removed)
  const next = {
    ...before,
    cells: sortCellsByPosition(reset.cells),
    rowCount: Math.max(before.rowCount, end.row),
    columnCount: Math.max(before.columnCount, end.column),
  }
  const lost = lostLinks(before, next)
  const cleaned = withoutLinks(next, lost)
  const groups = new Set(cells.filter(isGroupCell).map((c) => c.id))
  const sources = cleaned.sources.map((source) => {
    const from = original.sources.find((s) => s.id === source.id)
    if (!from || !used.has(source.id)) return source
    const extra = linksOf(from).filter((l) => groups.has(l.cellId)).map((l) => ({ ...l, cellId: ids.get(l.cellId)! }))
    return extra.length ? { ...source, links: [...linksOf(source), ...extra] } : source
  })
  const overflow = sources.find((s) => (s.links?.length ?? 0) > MAX_SOURCE_LINKS)
  if (overflow) return { error: `粘贴后来源「${overflow.name}」的关联超过上限（最多 ${MAX_SOURCE_LINKS} 条）` }
  const template = { ...cleaned, sources }

  const warnings: string[] = []
  if (overwritten.length) warnings.push(`将覆盖 ${rangeLabel(target)} 内的 ${overwritten.length} 个格子`)
  if (lost.length) {
    const extra = lost.length > 8 ? ` 等 ${lost.length} 条关联` : ''
    warnings.push(`将删掉${lostLinksText(lost.slice(0, 8))}${extra}`)
  }
  const references = lostReferences(before, template)
  if (references.length) warnings.push(`将${lostReferencesText(references)}`)
  const formulas = pasted.flatMap((c) => {
    const refs = formulaReferences(formulaOf(c) ?? '')
    return refs.length ? [{ cell: c, refs }] : []
  })
  if (formulas.length) warnings.push(`${formulas.length} 个公式仍引用原来的格子`)
  const missing = formulas.filter(({ refs }) => refs.some((r) => !remaining.has(r.cellId)))
  if (missing.length) {
    const labels = missing.slice(0, 8).map(({ cell }) => cellLabel(cell.row, cell.column)).join('、')
    const extra = missing.length > 8 ? ` 等 ${missing.length} 个格子` : ''
    warnings.push(`粘贴后 ${labels}${extra} 的公式引用将失效（#REF!）`)
  }
  const resets = reset.resetParents.map((r) => `${r.cellLabel} 的${PARENT_LABELS[r.axis]}从 ${r.removedParentLabel} 改回自动`)
  const changes = changedParents(before, template, { original, ids }, reset.resetParents)
  const parents = changedParentsText([...resets, ...changes])
  if (parents) warnings.push(parents)
  return { result: { template, selection: start, resetParents: reset.resetParents }, end, warnings }
}

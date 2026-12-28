import type { ReportCell, ReportTemplate } from '../../api/types'
import { changedParents, changedParentsText } from '../changedParents'
import {
  cellLabel, isMerged, MAX_CELLS, MAX_COLUMNS, MAX_ROWS, PARENT_LABELS,
  resetDanglingParents, sortCellsByPosition, type CellCoord, type GridMutationResult,
} from '../gridModel'
import { lostLinks, lostLinksText, withoutLinks } from '../lostLinks'
import { lostReferences, lostReferencesText } from '../lostReferences'
import { cellRange, cellsIn, rangeLabel, selectedRange } from '../mergeOps'
import { analyzeTemplateParents, blockLinesText, PARENT_AXES } from '../parents'
import { MAX_SOURCES } from '../sourceLimits'

export type Placement = { error: string } | { result: GridMutationResult; end: CellCoord; warnings: string[] }

function preserveParents(block: ReportTemplate, inserted: ReportCell[], combined: ReportTemplate) {
  const local = analyzeTemplateParents(block)
  const placed = analyzeTemplateParents(combined)
  for (const cell of inserted) {
    for (const axis of PARENT_AXES) {
      const expected = local.byCellId.get(cell.id)![axis].parent
      if (expected?.id !== placed.byCellId.get(cell.id)![axis].parent?.id) {
        cell[axis === 'left' ? 'leftParent' : 'upParent'] = expected
          ? { mode: 'CELL', cellId: expected.id } : { mode: 'NONE' }
      }
    }
  }
}

// Check both directions: a new block can also make a previously valid cell outside the target invalid.
function conflict(template: ReportTemplate, ids: Set<string>): string | undefined {
  const { blocks, byCellId } = analyzeTemplateParents(template)
  for (const axis of PARENT_AXES) {
    const vertical = axis === 'left'
    const outer = blocks[axis].filter((b) => !byCellId.get(b.expander.id)![axis].parent)
    for (const block of blocks[axis]) {
      const { expander, first, last } = block
      const added = ids.has(expander.id)
      const move = vertical ? '上方或下方' : '左边或右边'
      const hint = `${blockLinesText(axis, block)}会随 ${cellLabel(expander.row, expander.column)} 向${vertical ? '下' : '右'}展开，请将两块表格分开放在${move}`
      if (added && outer.includes(block) && outer.some((other) =>
        !ids.has(other.expander.id) && other.first <= last && other.last >= first &&
        (other.first !== first || other.last !== last))) return '扩展范围不一致。' + hint
      for (const cell of template.cells) {
        if (ids.has(cell.id) === added || cell.content.type === 'TEXT') continue
        const rect = cellRange(cell)
        const start = vertical ? rect.top : rect.left
        const end = vertical ? rect.bottom : rect.right
        if (start > last || end < first) continue
        const info = byCellId.get(cell.id)![axis]
        const inside = start >= first && end <= last && !(isMerged(cell) && start === first && end === last)
        if (info.noParentReason || (inside && !info.anchors.length)) {
          return `${cellLabel(cell.row, cell.column)} 与扩展范围冲突。${hint}`
        }
      }
    }
  }
}

/** The block already uses fresh IDs from cellIdAllocator(before), including its formula references. */
export function placeBlock(before: ReportTemplate, start: CellCoord, block: ReportTemplate): Placement {
  const end = { row: start.row + block.rowCount - 1, column: start.column + block.columnCount - 1 }
  if (end.row > MAX_ROWS || end.column > MAX_COLUMNS) {
    return { error: `插入范围超过上限（最多 ${MAX_ROWS} 行、${MAX_COLUMNS} 列）` }
  }
  const target = selectedRange(before, start, end)
  if (target.top !== start.row || target.left !== start.column || target.bottom !== end.row || target.right !== end.column) {
    return { error: '插入范围只覆盖合并格的一部分，请先拆分或换一个位置' }
  }
  const overwritten = cellsIn(before, target)
  if (before.cells.length - overwritten.length + block.cells.length > MAX_CELLS) {
    return { error: `插入后非空格子数超过上限（最多 ${MAX_CELLS} 个）` }
  }
  const source = block.sources[0]
  const sources = before.sources.some((s) => s.id === source.id) ? before.sources : [...before.sources, source]
  if (sources.length > MAX_SOURCES) return { error: `最多添加 ${MAX_SOURCES} 个数据来源` }
  const removed = new Map(overwritten.map((c) => [c.id, { label: cellLabel(c.row, c.column) }]))
  const kept = resetDanglingParents(before.cells.filter((c) => !removed.has(c.id)), removed)
  const inserted = block.cells.map((c) => ({ ...c, row: start.row + c.row - 1, column: start.column + c.column - 1 }))
  const next = {
    ...before, sources, cells: sortCellsByPosition([...kept.cells, ...inserted]),
    rowCount: Math.max(before.rowCount, end.row), columnCount: Math.max(before.columnCount, end.column),
  }
  preserveParents(block, inserted, next)
  const error = conflict(next, new Set(inserted.map((c) => c.id)))
  if (error) return { error }

  const lost = lostLinks(before, next)
  const template = withoutLinks(next, lost)
  const warnings: string[] = []
  if (overwritten.length) warnings.push(`将覆盖 ${rangeLabel(target)} 内的 ${overwritten.length} 个格子`)
  if (lost.length) warnings.push(`将删掉${lostLinksText(lost)}`)
  const references = lostReferences(before, template)
  if (references.length) warnings.push(`将${lostReferencesText(references)}`)
  const resets = kept.resetParents.map((r) => `${r.cellLabel} 的${PARENT_LABELS[r.axis]}从 ${r.removedParentLabel} 改回自动`)
  const parents = changedParentsText([...resets, ...changedParents(before, template, undefined, kept.resetParents)])
  if (parents) warnings.push(parents)
  return { result: { template, selection: start, resetParents: kept.resetParents }, end, warnings }
}

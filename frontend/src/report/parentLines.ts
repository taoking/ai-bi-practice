// The lines from the parents of the selected cell to it in the designer grid (#592, 架构 §3.7).
import type { ReportCell } from '../api/types'
import type { ParentAxis } from './gridModel'
import { PARENT_AXES, type TemplateParentAnalysis } from './parents'

export interface ParentEdge {
  axis: ParentAxis
  parent: ReportCell
  child: ReportCell
}

export interface Box {
  left: number
  top: number
  right: number
  bottom: number
}

/** From the outermost parent to the cell, for the left parents, then the up parents. */
export function parentEdges(cell: ReportCell | undefined, analysis: TemplateParentAnalysis): ParentEdge[] {
  const info = cell && analysis.byCellId.get(cell.id)
  if (!info) return []
  return PARENT_AXES.flatMap((axis) => {
    const chain = [...info[axis].anchors.filter((anchor) => anchor.id !== cell.id), cell]
    return chain.slice(1).map((child, i) => ({ axis, parent: chain[i], child }))
  })
}

/** Inside the padding of the cells, so that a line does not run through the text of the ones it passes. */
const INSET = 4
/** How far a line starts and ends inside its cells: between neighbours there would be next to nothing otherwise. */
const LEAD = 20
const TIP = 10

/**
 * From the lower right corner of the parent. A line to a left parent arrives along the row of the child, one to an
 * up parent along its column.
 */
export function edgePath(axis: ParentAxis, parent: Box, child: Box): string {
  const x = parent.right - INSET
  const y = parent.bottom - INSET
  const inColumn = x >= child.left && x <= child.right
  const inRow = y >= child.top && y <= child.bottom
  const endX = x < child.left ? child.left + TIP : child.right - TIP
  const endY = y < child.top ? child.top + TIP : child.bottom - TIP
  const start = axis === 'left' ? `M${x - LEAD} ${y}H${x}` : `M${x} ${y - LEAD}V${y}`
  if (inColumn) return `${start}V${endY}`
  if (inRow) return `${start}H${endX}`
  return axis === 'left' ? `${start}V${child.bottom - INSET}H${endX}` : `${start}H${child.right - INSET}V${endY}`
}

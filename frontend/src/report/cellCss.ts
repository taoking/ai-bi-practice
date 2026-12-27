// Lines around the cells of a printed report (架构 §3.8.1, openapi.yaml `ReportBorders`). For now only the grid lines
// and the line where the table is printed as two; #612 adds the styles and borders set in the template.
import type { ReportBorder } from '../api/types'
import type { RenderReportCell, RenderReportRow } from './tableGrid'

const GRID_LINE = '1px solid #999999'
const NO_LINE = 'none'

const BORDER_WIDTHS: Readonly<Record<ReportBorder['style'], number>> = { THIN: 1, MEDIUM: 2, THICK: 3 }
const DEFAULT_BORDER_COLOR = '#000000'

/** The border every printed cell has unless it says something else. */
export function gridLineCss(gridLines: boolean): string {
  return gridLines ? GRID_LINE : NO_LINE
}

function borderWidth(border: ReportBorder | undefined): number {
  return border ? BORDER_WIDTHS[border.style] : 0
}

/** The wider one, the first one when they are the same: the rule for neighbours that both set their common side. */
function winningBorder(first: ReportBorder | undefined, second: ReportBorder | undefined): ReportBorder | undefined {
  return borderWidth(second) > borderWidth(first) ? second : first
}

function borderCss(border: ReportBorder | undefined, gridLines: boolean): string {
  return border ? `${borderWidth(border)}px solid ${border.color ?? DEFAULT_BORDER_COLOR}` : gridLineCss(gridLines)
}

/** The side a cell has at the line between the two tables, in addition to its other styles. */
export type SeamCss = { borderTop: string } | { borderBottom: string }

/**
 * The line between two tables that are one table on the screen: the rows above the repeated header, and the header
 * with the rest. Lines are not collapsed across tables, so only one of them may draw it. That is always the header:
 * from the second page on it has nothing above it, and would have no line at the top otherwise.
 */
export function seamCss(
  above: readonly RenderReportRow[],
  headerRow: RenderReportRow | undefined,
  gridLines: boolean,
): Map<RenderReportCell, SeamCss> {
  const css = new Map<RenderReportCell, SeamCss>()
  const last = above.at(-1)?.row
  if (last === undefined || !headerRow) return css

  const bottomBorders = new Map<number, ReportBorder | undefined>()
  for (const { cells } of above) {
    for (const cell of cells) {
      if (cell.row + cell.rowSpan - 1 !== last) continue
      css.set(cell, { borderBottom: NO_LINE })
      for (let i = 0; i < cell.columnSpan; i++) bottomBorders.set(cell.column + i, cell.borders?.bottom)
    }
  }
  for (const cell of headerRow.cells) {
    // A side of a cell can only have one line here: below several cells, the widest one, the leftmost of those.
    let line: ReportBorder | undefined
    for (let i = 0; i < cell.columnSpan; i++) {
      line = winningBorder(line, winningBorder(bottomBorders.get(cell.column + i), cell.borders?.top))
    }
    css.set(cell, { borderTop: borderCss(line, gridLines) })
  }
  return css
}

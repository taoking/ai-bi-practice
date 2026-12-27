// Shared screen and print styles (architecture §3.8.2). Never forward arbitrary template properties to CSS.
import type { CSSProperties } from 'vue'
import type { ReportBorder, ReportBorders, ReportCellStyle } from '../api/types'
import { BORDER_SIDES, BORDER_WIDTHS, isBorderStyle, isFontSize, isReportColor } from './styleLimits'
import type { RenderReportCell, RenderReportRow } from './tableGrid'

const GRID_LINE = '1px solid #999999'
const NO_LINE = 'none'

const DEFAULT_BORDER_COLOR = '#000000'

/** The border every printed cell has unless it says something else. */
export function gridLineCss(gridLines: boolean): string {
  return gridLines ? GRID_LINE : NO_LINE
}

function borderWidth(border: ReportBorder | undefined): number {
  return border && isBorderStyle(border.style) ? BORDER_WIDTHS[border.style] : 0
}

/** The wider one, the first one when they are the same: the rule for neighbours that both set their common side. */
function winningBorder(first: ReportBorder | undefined, second: ReportBorder | undefined): ReportBorder | undefined {
  return borderWidth(second) > borderWidth(first) ? second : first
}

function borderCss(border: ReportBorder | undefined, gridLines: boolean): string {
  if (!border || !borderWidth(border)) return gridLineCss(gridLines)
  return `${borderWidth(border)}px solid ${isReportColor(border.color) ? border.color : DEFAULT_BORDER_COLOR}`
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

type Side = keyof ReportBorders
const property = { top: 'borderTop', right: 'borderRight', bottom: 'borderBottom', left: 'borderLeft' } as const
type Slot = Pick<RenderReportCell, 'row' | 'column' | 'rowSpan' | 'columnSpan'>

/** Both sides of an edge use the same segment keys, including every neighbour of a merged cell. */
function visitEdge(cell: Slot, side: Side, visit: (key: string) => boolean): boolean {
  const { row, column, rowSpan, columnSpan } = cell
  const horizontal = side === 'top' || side === 'bottom'
  const r = side === 'bottom' ? row + rowSpan : row
  const c = side === 'right' ? column + columnSpan : column
  for (let i = 0; i < (horizontal ? columnSpan : rowSpan); i++) {
    if (visit(horizontal ? `h${r}:${c + i}` : `v${r + i}:${c}`)) return true
  }
  return false
}

/** CSS collapses competing custom lines. Suppress only the default lines that would hide a neighbour's thin line. */
export function cellStyles<T extends Slot>(
  rows: readonly (readonly T[])[],
  styleOf: (cell: T) => ReportCellStyle | undefined,
): Map<T, CSSProperties> {
  const styles = new Map<T, CSSProperties>()
  const edges = new Set<string>()
  for (const row of rows) {
    for (const cell of row) {
      const style = styleOf(cell)
      if (!style) continue
      const css: CSSProperties = {}
      if (style.bold === true) css.fontWeight = 'bold'
      if (style.italic === true) css.fontStyle = 'italic'
      if (isFontSize(style.fontSize)) css.fontSize = `${style.fontSize}pt`
      if (isReportColor(style.color)) css.color = style.color
      if (isReportColor(style.backgroundColor)) css.backgroundColor = style.backgroundColor
      if (style.borders) {
        for (const side of BORDER_SIDES) {
          const border = style.borders[side]
          if (!borderWidth(border)) continue
          css[property[side]] = borderCss(border, false)
          visitEdge(cell, side, (key) => {
            edges.add(key)
            return false
          })
        }
      }
      if (Object.keys(css).length) styles.set(cell, css)
    }
  }
  if (!edges.size) return styles
  for (const row of rows) {
    for (const cell of row) {
      for (const side of BORDER_SIDES) {
        const css = styles.get(cell)
        if (!css?.[property[side]] && visitEdge(cell, side, (key) => edges.has(key))) {
          styles.set(cell, { ...css, [property[side]]: NO_LINE })
        }
      }
    }
  }
  return styles
}

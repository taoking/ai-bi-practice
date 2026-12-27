// Paper sizes, limits and defaults of the page settings (openapi.yaml `ReportPageSettings`). Apart from pageOps.ts so
// that compatibility.ts and gridModel.ts can use them without an import cycle.
import type { ReportOrientation, ReportPageMargins, ReportPaper, ReportResultPage } from '../api/types'

/** Width × height in millimetres, upright. */
export const PAPER_SIZES: Readonly<Record<ReportPaper, readonly [width: number, height: number]>> = {
  A3: [297, 420],
  A4: [210, 297],
  A5: [148, 210],
  LETTER: [215.9, 279.4],
}
export const PAPERS = Object.keys(PAPER_SIZES) as ReportPaper[]
export const ORIENTATIONS: readonly ReportOrientation[] = ['PORTRAIT', 'LANDSCAPE']

export const MARGIN_SIDES = ['top', 'right', 'bottom', 'left'] as const satisfies readonly (keyof ReportPageMargins)[]
/** Millimetres. The page number is printed in the bottom margin. */
export const MIN_MARGINS: Readonly<ReportPageMargins> = { top: 5, right: 5, bottom: 10, left: 5 }
export const MAX_MARGIN = 50

export const MAX_HEADER_ROWS = 10
export const MAX_HEADER_ROW_NUMBER = 200

/** What a report without page settings is printed with. */
export const DEFAULT_PAGE = {
  paper: 'A4',
  orientation: 'LANDSCAPE',
  margins: { top: 10, right: 10, bottom: 15, left: 10 },
  gridLines: true,
} as const satisfies ReportResultPage

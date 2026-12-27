// `@page` of a printed report (架构 §3.8.1, openapi.yaml `ReportResultPage`). Made of the sizes of known papers and of
// numbers only, no text from the API gets into it.
import type { ReportResult, ReportResultPage } from '../../api/types'
import { DEFAULT_PAGE, MARGIN_SIDES, PAPER_SIZES } from '../pageLimits'

const PIXELS_PER_MM = 96 / 25.4

/** The page settings of a result. Not there in one from a backend before v2.0 Sprint 4: the defaults. */
export function pageOf(result: ReportResult): ReportResultPage {
  return result.page ?? DEFAULT_PAGE
}

/** In millimetres, turned as it is printed. */
function paperSize({ paper, orientation }: ReportResultPage): readonly [width: number, height: number] {
  const [width, height] = PAPER_SIZES[paper]
  return orientation === 'LANDSCAPE' ? [height, width] : [width, height]
}

/** Within the margins, in CSS pixels. */
export function printableSize(page: ReportResultPage): { width: number; height: number } {
  const [width, height] = paperSize(page)
  const { top, right, bottom, left } = page.margins
  return { width: (width - left - right) * PIXELS_PER_MM, height: (height - top - bottom) * PIXELS_PER_MM }
}

export function pageCss(page: ReportResultPage): string {
  const size = paperSize(page).map((mm) => `${mm}mm`).join(' ')
  const margins = MARGIN_SIDES.map((side) => `${page.margins[side]}mm`).join(' ')
  return `@page { size: ${size}; margin: ${margins};
  @bottom-center { content: "第 " counter(page) " 页 / 共 " counter(pages) " 页"; font-size: 9pt; } }`
}

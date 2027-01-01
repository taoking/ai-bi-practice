// Replacing the canvas of a report by what `importReportTemplate` read from an Excel file (#678, 架构 §2.15.16).
// What to keep and what goes: v2.0 Sprint 6 plan §5.1.
import type { ReportTemplate, ReportTemplateImport } from '../api/types'
import { cloneTemplate, setPage, type GridMutationResult } from './gridModel'
import { linksOf } from './lostLinks'
import { rowsText } from './pageOps'
import { isBoundContent } from './templateOps'

/** `BI_MAX_REQUEST_BYTES`: the backend does not read more. */
export const MAX_IMPORT_BYTES = 1024 * 1024

/** What can be told without the backend, which checks the content. `null`: nothing wrong. */
export function importFileProblem(file: Pick<File, 'name' | 'size'>): string | null {
  if (!/\.xlsx$/i.test(file.name)) return '只能上传 .xlsx 文件。其他格式请在 Excel 里另存为 .xlsx 再上传'
  if (file.size > MAX_IMPORT_BYTES) {
    const size = (Math.ceil((file.size / MAX_IMPORT_BYTES) * 10) / 10).toFixed(1) // up: never "1.0 MB, at most 1 MB"
    return `文件有 ${size} MB，最多 1 MB，图片也算在内。图片本来就不会导入，请删掉图片和不需要的工作表再上传`
  }
  return null
}

/**
 * Everything that refers to a cell or a row of the old canvas goes with it: links, and header rows given by number.
 * Sources, parameters and the rest of the page settings stay.
 */
export function replaceCanvas(template: ReportTemplate, imported: ReportTemplateImport): GridMutationResult {
  const next = cloneTemplate(template)
  const { rowCount, columnCount, cells, columnWidths } = structuredClone(imported)
  Object.assign(next, { rowCount, columnCount, cells })
  if (columnWidths.length > 0) next.columnWidths = columnWidths
  else delete next.columnWidths
  for (const source of next.sources) delete source.links
  if (next.page?.headerRows?.mode === 'ROWS') setPage(next, { ...next.page, headerRows: { mode: 'AUTO' } })
  return { template: next, selection: { row: 1, column: 1 }, resetParents: [] }
}

/** What `replaceCanvas` takes away, one line each, to be asked about first; empty when nothing is lost. */
export function canvasLosses(template: ReportTemplate): string[] {
  const { cells } = template
  const bound = cells.filter((cell) => isBoundContent(cell.content)).length
  const formulas = cells.filter((cell) => cell.content?.type === 'FORMULA').length
  const conditions = cells.reduce((sum, cell) => sum + (cell.conditions?.length ?? 0), 0)
  const links = template.sources.reduce((sum, source) => sum + linksOf(source).length, 0)
  const widths = template.columnWidths?.length ?? 0
  const { mode, from, to } = template.page?.headerRows ?? {}
  return [
    ...(cells.length > 0 ? [`全部 ${cells.length} 个格子，连同文字、合并和样式`] : []),
    ...(bound > 0 ? [`${bound} 个格子的字段绑定`] : []),
    ...(formulas > 0 ? [`${formulas} 个公式`] : []),
    ...(conditions > 0 ? [`${conditions} 条条件格式`] : []),
    ...(links > 0 ? [`${links} 条来源关联`] : []),
    ...(widths > 0 ? [`${widths} 列设过的列宽`] : []),
    ...(mode === 'ROWS' && from !== undefined && to !== undefined
      ? [`指定的重复表头行（${rowsText({ from, to })}），恢复为自动`]
      : []),
  ]
}

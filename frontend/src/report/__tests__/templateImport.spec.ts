// Replacing the canvas by an uploaded Excel file (#678; v2.0 Sprint 6 plan §5.1): what stays, what goes, what is asked.
import { describe, expect, it } from 'vitest'
import type { ReportTemplate, ReportTemplateImport } from '../../api/types'
import { createEmptyTemplate } from '../gridModel'
import { canvasLosses, importFileProblem, MAX_IMPORT_BYTES, replaceCanvas } from '../templateImport'

const SUM = { type: 'AGGREGATE', sourceId: 's1', fieldId: 3, aggregation: 'SUM' } as const

/** Two sources linked to each other's groups, with a filter and a parameter, and row 5 given as the header. */
function designed(): ReportTemplate {
  return {
    templateVersion: 1, rowCount: 9, columnCount: 4,
    parameters: [{ id: 'p1', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING', required: true }],
    sources: [
      {
        id: 's1', name: '本月', datasetId: 1, links: [{ cellId: 'b', fieldId: 2 }],
        filters: [{ fieldId: 2, operator: 'EQ', parameterId: 'p1' }],
      },
      { id: 's2', name: '上月', datasetId: 2, filters: [], links: [{ cellId: 'a', fieldId: 2 }] },
    ],
    cells: [
      { id: 't', row: 5, column: 1, content: { type: 'TEXT', text: '标题' } },
      { id: 'a', row: 6, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 2 } },
      { id: 'b', row: 8, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's2', fieldId: 2 } },
      {
        id: 'c', row: 6, column: 2, content: SUM,
        conditions: [
          { operator: 'LT', values: [0], style: { color: '#FF0000' } },
          { operator: 'GT', values: [9], style: { bold: true } },
        ],
      },
      { id: 'd', row: 6, column: 3, content: { type: 'FORMULA', expression: '{c} * 2' } },
    ],
    columnWidths: [{ column: 2, width: 200 }],
    page: {
      paper: 'A3', orientation: 'PORTRAIT', margins: { top: 5, right: 5, bottom: 5, left: 5 },
      headerRows: { mode: 'ROWS', from: 5, to: 5 },
    },
  }
}

const form: ReportTemplateImport = {
  rowCount: 3, columnCount: 2, columnWidths: [{ column: 1, width: 120 }],
  cells: [{ id: 'n1', row: 1, column: 1, columnSpan: 2, content: { type: 'TEXT', text: '月报' } }],
  notices: [],
}

describe('replaceCanvas', () => {
  it('takes cells, size and widths of the file; keeps sources, filters, parameters and paper; drops what refers to old cells', () => {
    const before = designed()
    const { template, selection } = replaceCanvas(before, form)
    const { templateVersion, parameters, sources } = designed()
    expect(template).toEqual({
      templateVersion, parameters,
      sources: sources.map(({ id, name, datasetId, filters }) => ({ id, name, datasetId, filters })),
      rowCount: 3, columnCount: 2, columnWidths: form.columnWidths, cells: form.cells,
      page: { paper: 'A3', orientation: 'PORTRAIT', margins: { top: 5, right: 5, bottom: 5, left: 5 } },
    })
    expect(selection).toEqual({ row: 1, column: 1 })
    expect(before).toEqual(designed()) // undo goes back to it
  })

  it('header rows: given ones fall back to automatic even when the file has as many; "none" stays', () => {
    const ofRows = { ...designed(), page: { headerRows: { mode: 'ROWS', from: 1, to: 1 } } } satisfies ReportTemplate
    expect(replaceCanvas(ofRows, form).template).not.toHaveProperty('page')
    const none = { ...designed(), page: { headerRows: { mode: 'NONE' } } } satisfies ReportTemplate
    expect(replaceCanvas(none, form).template.page).toEqual({ headerRows: { mode: 'NONE' } })
  })

  it('a file without widths leaves none of the old ones', () => {
    expect(replaceCanvas(designed(), { ...form, columnWidths: [] }).template).not.toHaveProperty('columnWidths')
  })
})

describe('canvasLosses', () => {
  it('names each kind with its number', () => {
    expect(canvasLosses(designed())).toEqual([
      '全部 5 个格子，连同文字、合并和样式',
      '3 个格子的字段绑定',
      '1 个公式',
      '2 条条件格式',
      '2 条来源关联',
      '1 列设过的列宽',
      '指定的重复表头行（第 5 行），恢复为自动',
    ])
  })

  it('nothing on an empty canvas, whatever its sources, parameters and paper; header rows alone count', () => {
    const { parameters, page } = designed()
    const sources = [{ id: 's1', name: '本月', datasetId: 1, filters: [] }]
    const empty: ReportTemplate = { ...createEmptyTemplate(), parameters, sources, page: { paper: 'A3', headerRows: { mode: 'NONE' } } }
    expect(canvasLosses(empty)).toEqual([])
    expect(canvasLosses({ ...empty, page })).toEqual(['指定的重复表头行（第 5 行），恢复为自动'])
  })
})

describe('importFileProblem', () => {
  it('only .xlsx, in any case', () => {
    expect(importFileProblem({ name: '月报.XLSX', size: 10 })).toBeNull()
    for (const name of ['月报.xls', '月报.xlsm', 'xlsx', '月报.xlsx.zip']) {
      expect(importFileProblem({ name, size: 10 })).toContain('只能上传 .xlsx 文件')
    }
  })

  it('exactly 1 MB is fine, one byte more is not, and pictures are mentioned', () => {
    expect(importFileProblem({ name: 'a.xlsx', size: MAX_IMPORT_BYTES })).toBeNull()
    const problem = importFileProblem({ name: 'a.xlsx', size: MAX_IMPORT_BYTES + 1 })
    expect(problem).toContain('文件有 1.1 MB，最多 1 MB，图片也算在内')
  })
})

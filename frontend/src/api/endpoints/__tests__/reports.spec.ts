// /api/reports/* endpoint wrappers (openapi.yaml tag `reports`, PRD US-96, US-97).
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createReport,
  deleteReport,
  exportReport,
  getReport,
  getReportSql,
  getReportTemplate,
  importReportTemplate,
  listReports,
  previewReport,
  previewReportSql,
  publishReport,
  renderReport,
  unpublishReport,
  updateReport,
} from '../reports'
import {
  minimalReportTemplate,
  minimalReportTemplateDetail,
  reportPage,
  t1ReportResult,
  unpublishedReportDetail,
} from '../../../test/fixtures/reports'
import { reportSql } from '../../../test/fixtures/generatedSql'

const { request, requestFile } = vi.hoisted(() => ({ request: vi.fn(), requestFile: vi.fn() }))
vi.mock('../../http', () => ({ request, requestFile }))

beforeEach(() => {
  request.mockReset()
  requestFile.mockReset()
})

describe('reports API endpoints', () => {
  it('listReports sends GET /reports with query and signal', async () => {
    request.mockResolvedValue(reportPage)
    const signal = new AbortController().signal
    const res = await listReports({ page: 2, size: 10, q: '华东', sort: 'updatedAt,desc' }, signal)
    expect(res).toBe(reportPage)
    expect(request).toHaveBeenCalledWith('GET', '/reports', {
      query: { page: 2, size: 10, q: '华东', sort: 'updatedAt,desc' },
      signal,
    })
  })

  it('createReport sends POST /reports with body', async () => {
    request.mockResolvedValue(unpublishedReportDetail)
    const body = { name: '新报表', description: '说明', template: minimalReportTemplate }
    const res = await createReport(body)
    expect(res).toBe(unpublishedReportDetail)
    expect(request).toHaveBeenCalledWith('POST', '/reports', { body })
  })

  it('previewReport sends POST /reports/preview with body and signal', async () => {
    request.mockResolvedValue(t1ReportResult)
    const signal = new AbortController().signal
    const body = { template: minimalReportTemplate }
    const res = await previewReport(body, signal)
    expect(res).toBe(t1ReportResult)
    expect(request).toHaveBeenCalledWith('POST', '/reports/preview', { body, signal })
  })

  it('previewReportSql and getReportSql send POST with body and signal', async () => {
    request.mockResolvedValue(reportSql)
    const signal = new AbortController().signal
    const body = { template: minimalReportTemplate, parameters: { p1: '华东' } }
    expect(await previewReportSql(body, signal)).toBe(reportSql)
    expect(request).toHaveBeenLastCalledWith('POST', '/reports/preview/sql', { body, signal })
    expect(await getReportSql(21, undefined, signal)).toBe(reportSql)
    expect(request).toHaveBeenLastCalledWith('POST', '/reports/21/sql', { body: {}, signal })
  })

  it('importReportTemplate sends the file as it is, with the type of the contract whatever its own is', async () => {
    const signal = new AbortController().signal
    const file = new File(['PK'], '月报.xlsx')
    expect(file.type).toBe('')
    await importReportTemplate(file, signal)
    expect(request).toHaveBeenCalledWith('POST', '/reports/template-import', {
      body: file,
      contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      signal,
    })
  })

  it('getReport sends GET /reports/{id} with signal', async () => {
    request.mockResolvedValue(unpublishedReportDetail)
    const signal = new AbortController().signal
    const res = await getReport(21, signal)
    expect(res).toBe(unpublishedReportDetail)
    expect(request).toHaveBeenCalledWith('GET', '/reports/21', { signal })
  })

  it('updateReport sends PUT /reports/{id} with body', async () => {
    request.mockResolvedValue(unpublishedReportDetail)
    const body = { name: '改名', description: null, template: minimalReportTemplate, version: 3 }
    const res = await updateReport(21, body)
    expect(res).toBe(unpublishedReportDetail)
    expect(request).toHaveBeenCalledWith('PUT', '/reports/21', { body })
  })

  it('deleteReport sends DELETE /reports/{id}', async () => {
    request.mockResolvedValue(undefined)
    const res = await deleteReport(21)
    expect(res).toBeUndefined()
    expect(request).toHaveBeenCalledWith('DELETE', '/reports/21')
  })

  it('getReportTemplate sends GET /reports/{id}/template with signal', async () => {
    request.mockResolvedValue(minimalReportTemplateDetail)
    const signal = new AbortController().signal
    const res = await getReportTemplate(21, signal)
    expect(res).toBe(minimalReportTemplateDetail)
    expect(request).toHaveBeenCalledWith('GET', '/reports/21/template', { signal })
  })

  it('renderReport sends POST /reports/{id}/render with default empty body and signal', async () => {
    request.mockResolvedValue(t1ReportResult)
    const signal = new AbortController().signal
    const res = await renderReport(21, undefined, signal)
    expect(res).toBe(t1ReportResult)
    expect(request).toHaveBeenCalledWith('POST', '/reports/21/render', { body: {}, signal })
  })

  it.each([
    ['publish', publishReport],
    ['unpublish', unpublishReport],
  ] as const)('%s sends POST with the version', async (path, call) => {
    request.mockResolvedValue(unpublishedReportDetail)
    expect(await call(21, { version: 3 })).toBe(unpublishedReportDetail)
    expect(request).toHaveBeenCalledWith('POST', `/reports/21/${path}`, { body: { version: 3 } })
  })

  it('exportReport asks for an .xlsx file with the parameters and signal', async () => {
    const file = { blob: new Blob(), filename: 'a.xlsx' }
    requestFile.mockResolvedValue(file)
    const signal = new AbortController().signal
    expect(await exportReport(21, { parameters: { p: 1 } }, signal)).toBe(file)
    expect(requestFile).toHaveBeenCalledWith(
      'POST',
      '/reports/21/export',
      'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      { body: { parameters: { p: 1 } }, signal },
    )
  })
})

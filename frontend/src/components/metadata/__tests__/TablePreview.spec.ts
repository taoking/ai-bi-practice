// Table preview (US-17): fetches the first rows of the picked table; QUERY_FAILED asks for a resync.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { SourceTable } from '../../../api/types'
import { productsPreview, regionsPreview } from '../../../test/fixtures/metadata'
import TablePreview from '../TablePreview.vue'

const api = vi.hoisted(() => ({ previewSourceTable: vi.fn() }))
vi.mock('../../../api/endpoints/datasources', () => api)

const PRODUCTS: SourceTable = { schema: 'sample', name: 'products', type: 'TABLE' }
const REGIONS: SourceTable = { schema: 'sample', name: 'regions', type: 'TABLE' }

async function mountPreview(table: SourceTable = PRODUCTS): Promise<VueWrapper> {
  const w = mount(TablePreview, { props: { datasourceId: 1, table }, attachTo: document.body })
  await flushPromises()
  return w
}

beforeEach(() => {
  api.previewSourceTable.mockReset()
  api.previewSourceTable.mockResolvedValue(productsPreview)
  document.body.innerHTML = ''
})

describe('TablePreview (US-17)', () => {
  it('fetches the preview of the table and shows it with the truncation notice', async () => {
    const w = await mountPreview()

    expect(api.previewSourceTable).toHaveBeenCalledWith(1, { schema: 'sample', table: 'products' }, expect.any(AbortSignal))
    expect(w.get('[data-testid="table-preview-title"]').text()).toBe('sample.products')
    expect(w.findAll('.el-table__body tbody tr')).toHaveLength(3)
    expect(w.get('[data-testid="truncated-notice"]').text()).toBe('结果已截断，只显示前 3 行')
    expect(w.text()).toContain('[不支持的类型]')
  })

  it('marks views', async () => {
    const w = await mountPreview({ schema: 'sample', name: 'slow_view', type: 'VIEW' })
    expect(w.get('[data-testid="table-preview-title"]').text()).toBe('sample.slow_view（视图）')
  })

  it('shows "加载中" until the rows arrive', async () => {
    api.previewSourceTable.mockReturnValue(new Promise(() => undefined))
    const w = await mountPreview()
    expect(w.find('[data-testid="table-preview-loading"]').exists()).toBe(true)
  })

  it('502 QUERY_FAILED: asks to sync the metadata again, with the request ID', async () => {
    api.previewSourceTable.mockRejectedValue(
      new ApiError(502, { code: 'QUERY_FAILED', message: '数据源执行查询出错', requestId: 'req-1' }),
    )
    const w = await mountPreview()

    const error = w.get('[data-testid="table-preview-error"]')
    expect(error.text()).toContain('请重新同步元数据')
    expect(error.text()).toContain('数据源执行查询出错')
    expect(w.get('[data-testid="request-id"]').text()).toBe('req-1')
    expect(w.find('[data-testid="preview-table"]').exists()).toBe(false)
  })

  it('404 TABLE: the table left the metadata, refresh the tree', async () => {
    api.previewSourceTable.mockRejectedValue(
      new ApiError(404, { code: 'NOT_FOUND', message: '表不存在', requestId: 'r', details: { resourceType: 'TABLE' } }),
    )
    const w = await mountPreview()
    expect(w.get('[data-testid="table-preview-error"]').text()).toContain('这张表已不在表结构里，请刷新表结构树')
  })

  // PR #156 review: a deleted datasource is not a missing table.
  it('404 DATASOURCE: says the datasource was deleted, not the table', async () => {
    api.previewSourceTable.mockRejectedValue(
      new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', requestId: 'r', details: { resourceType: 'DATASOURCE' } }),
    )
    const w = await mountPreview()
    const text = w.get('[data-testid="table-preview-error"]').text()
    expect(text).toContain('这个数据源已被删除')
    expect(text).not.toContain('表结构树')
  })

  it('404 without resourceType: shows the backend message', async () => {
    api.previewSourceTable.mockRejectedValue(new ApiError(404, { code: 'NOT_FOUND', message: '资源不存在', requestId: 'r' }))
    const w = await mountPreview()
    const text = w.get('[data-testid="table-preview-error"]').text()
    expect(text).toContain('资源不存在')
    expect(text).not.toContain('表结构树')
  })

  it('other errors show their message', async () => {
    api.previewSourceTable.mockRejectedValue(new ApiError(504, { code: 'QUERY_TIMEOUT', message: '查询超时', requestId: 'r' }))
    const w = await mountPreview()
    expect(w.get('[data-testid="table-preview-error"]').text()).toContain('查询超时')
  })

  it('another table: cancels the running request and shows only the new result', async () => {
    let resolveFirst: (v: unknown) => void = () => undefined
    api.previewSourceTable
      .mockReturnValueOnce(new Promise((r) => (resolveFirst = r)))
      .mockResolvedValueOnce(regionsPreview)
    const w = await mountPreview()
    const firstSignal = api.previewSourceTable.mock.calls[0][2] as AbortSignal

    await w.setProps({ table: REGIONS })
    await flushPromises()
    expect(firstSignal.aborted).toBe(true)
    resolveFirst(productsPreview)
    await flushPromises()

    expect(w.get('[data-testid="table-preview-title"]').text()).toBe('sample.regions')
    expect(w.findAll('.el-table__body tbody tr')).toHaveLength(5)
    expect(w.find('[data-testid="truncated-notice"]').exists()).toBe(false)
  })

  it('refresh fetches again; a failure after success replaces the rows with the error', async () => {
    const w = await mountPreview()
    api.previewSourceTable.mockRejectedValueOnce(
      new ApiError(502, { code: 'QUERY_FAILED', message: 'relation does not exist', requestId: 'r2' }),
    )
    await w.get('[data-testid="table-preview-refresh"]').trigger('click')
    await flushPromises()

    expect(api.previewSourceTable).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="table-preview-error"]').exists()).toBe(true)
  })

  it('aborts the request when unmounted', async () => {
    api.previewSourceTable.mockReturnValue(new Promise(() => undefined))
    const w = await mountPreview()
    const signal = api.previewSourceTable.mock.calls[0][2] as AbortSignal
    w.unmount()
    expect(signal.aborted).toBe(true)
  })
})

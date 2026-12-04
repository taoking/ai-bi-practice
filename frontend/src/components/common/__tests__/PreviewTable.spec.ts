// Preview table (US-17, US-25): headers with name and type, UNKNOWN cells, no sorting, truncation.
import { afterEach, describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type { QueryResult } from '../../../api/types'
import { productsPreview, regionsPreview } from '../../../test/fixtures/metadata'
import PreviewTable from '../PreviewTable.vue'

async function mountTable(result: QueryResult) {
  const w = mount(PreviewTable, { props: { result }, attachTo: document.body })
  await flushPromises()
  return w
}

type Wrapper = Awaited<ReturnType<typeof mountTable>>
const bodyRows = (w: Wrapper) => w.findAll('.el-table__body tbody tr')
const cells = (w: Wrapper, i: number) => bodyRows(w)[i].findAll('td').map((td) => td.text())

afterEach(() => {
  document.body.innerHTML = ''
})

describe('PreviewTable', () => {
  it('headers show the column name and its type', async () => {
    const w = await mountTable(productsPreview)
    const headers = w.findAll('[data-testid="preview-header"]').map((h) => [
      h.get('.preview-table__name').text(),
      h.get('[data-testid="preview-header-type"]').text(),
    ])
    expect(headers).toEqual([
      ['product_code', '文本'],
      ['product_name', '文本'],
      ['unit_price', '小数'],
      ['is_active', '布尔'],
      ['launched_on', '日期'],
      ['spec_json', '未知类型'],
    ])
  })

  it('shows the rows in the order returned; UNKNOWN values read "[不支持的类型]", other nulls "—"', async () => {
    const w = await mountTable(productsPreview)
    expect(bodyRows(w)).toHaveLength(3)
    expect(cells(w, 0)).toEqual(['P001', '笔记本 A', '4999', '是', '2024-03-01', '[不支持的类型]'])
    expect(cells(w, 1)).toEqual(['P002', '鼠标 "无线"', '89.9', '是', '—', '[不支持的类型]'])
    expect(cells(w, 2)[0]).toBe('P003')
  })

  it('has no header sort (previews are not sorted, #19)', async () => {
    const w = await mountTable(regionsPreview)
    expect(w.find('.caret-wrapper').exists()).toBe(false)
    expect(w.findAll('th.is-sortable')).toHaveLength(0)
  })

  it('shows the US-25 notice only when truncated', async () => {
    const truncated = await mountTable(productsPreview)
    expect(truncated.get('[data-testid="truncated-notice"]').text()).toBe('结果已截断，只显示前 3 行')

    const full = await mountTable(regionsPreview)
    expect(full.find('[data-testid="truncated-notice"]').exists()).toBe(false)
    expect(bodyRows(full)).toHaveLength(5)
  })

  it('an empty result says "没有数据"', async () => {
    const w = await mountTable({ ...regionsPreview, rows: [], rowCount: 0 })
    expect(w.get('.el-table__empty-text').text()).toBe('没有数据')
  })
})

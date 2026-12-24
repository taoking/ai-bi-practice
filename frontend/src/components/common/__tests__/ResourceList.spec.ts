import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { ElTable, ElTableColumn } from 'element-plus'
import type { ListParams, Page } from '../../../api/types'
import { useList, type UseList } from '../../../composables/useList'
import ResourceList from '../ResourceList.vue'

const { handleApiError } = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../../utils/handleError', () => ({ handleApiError }))

interface Row {
  id: number
  name: string
}

const ROWS: Row[] = Array.from({ length: 25 }, (_, i) => ({ id: i + 1, name: `item-${i + 1}` }))

const fetch = vi.fn<(params: ListParams, signal: AbortSignal) => Promise<Page<Row>>>()

function serve(rows: Row[]) {
  fetch.mockImplementation(async (params) => {
    const matched = rows.filter((r) => !params.q || r.name.includes(params.q))
    const start = (params.page - 1) * params.size
    return { items: matched.slice(start, start + params.size), page: params.page, size: params.size, total: matched.length }
  })
}

async function mountList(props: { canCreate?: boolean; emptyNote?: string; filtered?: boolean } = {}) {
  let list!: UseList<Row>
  const Host = defineComponent({
    emits: ['create'],
    setup(_, { emit }) {
      list = useList<Row>({ fetch })
      return () =>
        h(
          ResourceList<Row>,
          { list, resourceName: '图表', ...props, onCreate: () => emit('create') },
          {
            default: () => h(ElTableColumn, { prop: 'name', label: '名称', sortable: 'custom' }),
            actions: () => h('button', { 'data-test': 'toolbar-action' }, '新建'),
          },
        )
    },
  })
  const wrapper = mount(Host, { attachTo: document.body })
  await flushPromises()
  return { wrapper, list }
}

beforeEach(() => {
  fetch.mockReset()
  handleApiError.mockReset()
  document.body.innerHTML = ''
})

describe('ResourceList (US-70)', () => {
  it('shows the rows, the toolbar slot and the total', async () => {
    serve(ROWS)
    const { wrapper } = await mountList()

    expect(wrapper.findAll('.el-table__body tr')).toHaveLength(20)
    expect(wrapper.text()).toContain('item-1')
    expect(wrapper.find('[data-test="toolbar-action"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="list-pagination"]').text()).toContain('25')
  })

  it('searches 300 ms after typing and keeps the term when paging', async () => {
    serve(ROWS)
    const { wrapper, list } = await mountList()
    fetch.mockClear()

    await wrapper.get('input[data-test="list-search"]').setValue('item-1')
    expect(fetch).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledOnce())
    expect(fetch.mock.calls[0][0]).toEqual({ page: 1, size: 20, q: 'item-1' })
    await flushPromises()

    // 11 matches (item-1, item-10..19); switch to 10 per page, then click page 2.
    list.setSize(10)
    await flushPromises()
    await wrapper.get('[data-test="list-pagination"] .el-pager li:nth-child(2)').trigger('click')
    await flushPromises()
    expect(fetch.mock.calls.at(-1)?.[0]).toEqual({ page: 2, size: 10, q: 'item-1' })
    expect(wrapper.findAll('.el-table__body tr')).toHaveLength(1)
  })

  it('turns a header sort click into `field,asc|desc`, and back to the default on the third click', async () => {
    serve(ROWS)
    const { wrapper } = await mountList()
    fetch.mockClear()

    const header = wrapper.get('.el-table__header th .cell')
    await header.trigger('click')
    await flushPromises()
    expect(fetch.mock.calls.at(-1)?.[0]).toEqual({ page: 1, size: 20, sort: 'name,asc' })

    await header.trigger('click')
    await flushPromises()
    expect(fetch.mock.calls.at(-1)?.[0]).toEqual({ page: 1, size: 20, sort: 'name,desc' })

    await header.trigger('click')
    await flushPromises()
    expect(fetch.mock.calls.at(-1)?.[0]).toEqual({ page: 1, size: 20 })
  })

  it('sends one request per sort click (syncing the arrow does not echo)', async () => {
    serve(ROWS)
    const { wrapper } = await mountList()
    fetch.mockClear()

    await wrapper.get('.el-table__header th .cell').trigger('click')
    await flushPromises()
    expect(fetch).toHaveBeenCalledOnce()
    expect(wrapper.get('.el-table__header th').classes()).toContain('ascending')
  })

  // PR #61 review: after a failed request the arrow must match the rows still shown.
  it('moves the sort arrow back when the sorted request fails', async () => {
    serve(ROWS)
    const { wrapper, list } = await mountList()
    fetch.mockClear()
    fetch.mockRejectedValueOnce(new Error('boom'))

    await wrapper.get('.el-table__header th .cell').trigger('click')
    await flushPromises()

    expect(handleApiError).toHaveBeenCalledOnce()
    expect(list.sort.value).toBeUndefined()
    const th = wrapper.get('.el-table__header th')
    expect(th.classes()).not.toContain('ascending')
    expect(th.classes()).not.toContain('descending')
    expect(fetch).toHaveBeenCalledOnce()
  })

  it('empty list: guidance with a create button for those allowed to create', async () => {
    serve([])
    const { wrapper } = await mountList({ canCreate: true })

    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有图表')
    await wrapper.get('[data-test="list-empty-create"]').trigger('click')
    expect(wrapper.emitted('create')).toHaveLength(1)
    expect(wrapper.find('[data-test="list-pagination"]').exists()).toBe(false)
  })

  it('empty list: no create button without the permission', async () => {
    serve([])
    const { wrapper } = await mountList({ canCreate: false })

    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有图表')
    expect(wrapper.find('[data-test="list-empty-create"]').exists()).toBe(false)
  })

  it('empty note: with "还没有…", not when a search or a filter found nothing', async () => {
    serve([])
    const { wrapper } = await mountList({ emptyNote: '一句说明' })
    expect(wrapper.get('[data-test="list-empty-note"]').text()).toBe('一句说明')

    const filtered = await mountList({ emptyNote: '一句说明', filtered: true })
    expect(filtered.wrapper.get('[data-test="list-empty"]').text()).toContain('没有符合筛选条件的图表')
    expect(filtered.wrapper.find('[data-test="list-empty-note"]').exists()).toBe(false)

    await wrapper.get('input[data-test="list-search"]').setValue('nothing')
    await vi.waitFor(() => expect(wrapper.get('[data-test="list-empty"]').text()).toContain('没有与「nothing」匹配的图表'))
    expect(wrapper.find('[data-test="list-empty-note"]').exists()).toBe(false)
  })

  it('no search match: says so and offers to clear the search instead of creating', async () => {
    serve(ROWS)
    const { wrapper } = await mountList({ canCreate: true })

    await wrapper.get('input[data-test="list-search"]').setValue('nothing')
    await vi.waitFor(() => expect(wrapper.find('[data-test="list-empty"]').exists()).toBe(true))
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('没有与「nothing」匹配的图表')
    expect(wrapper.find('[data-test="list-empty-create"]').exists()).toBe(false)

    fetch.mockClear()
    await wrapper.get('[data-test="list-clear-search"]').trigger('click')
    await flushPromises()
    expect(fetch.mock.calls.at(-1)?.[0]).toEqual({ page: 1, size: 20 })
    expect(wrapper.findAll('.el-table__body tr')).toHaveLength(20)
    expect((wrapper.get('input[data-test="list-search"]').element as HTMLInputElement).value).toBe('')
  })

  it('shows no empty guidance before the first answer', async () => {
    fetch.mockReturnValue(new Promise(() => undefined))
    const { wrapper } = await mountList({ canCreate: true })
    expect(wrapper.find('[data-test="list-empty"]').exists()).toBe(false)
    expect(wrapper.findComponent(ElTable).exists()).toBe(true)
  })
})

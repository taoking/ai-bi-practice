// Schema tree (US-16): datasource → schema → table / view → column, search by table name, select.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { SourceTableList } from '../../../api/types'
import { productColumns, sampleTables } from '../../../test/fixtures/metadata'
import SchemaTree from '../SchemaTree.vue'

const api = vi.hoisted(() => ({
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => api)

const ui = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))

const DATASOURCE = { id: 1, name: '示例库（只读）' }

async function mountTree(props: Record<string, unknown> = {}): Promise<VueWrapper> {
  const w = mount(SchemaTree, { props: { datasource: DATASOURCE, ...props }, attachTo: document.body })
  await flushPromises()
  return w
}

/** Labels of the rendered nodes of a kind, in tree order. */
function labels(w: VueWrapper, kind: string): string[] {
  return w.findAll(`[data-test="node-${kind}"] .schema-tree__label`).map((n) => n.text())
}

function node(w: VueWrapper, kind: string, label: string) {
  const found = w.findAll(`[data-test="node-${kind}"]`).find((n) => n.get('.schema-tree__label').text() === label)
  if (!found) throw new Error(`no ${kind} node ${label}`)
  return found
}

/** Clicks the row of a node (expands it and emits node-click). */
async function click(w: VueWrapper, kind: string, label: string): Promise<void> {
  const content = node(w, kind, label).element.closest('.el-tree-node__content')
  if (!content) throw new Error('no node content')
  ;(content as HTMLElement).click()
  await flushPromises()
}

async function search(w: VueWrapper, text: string): Promise<void> {
  await w.get('input[data-testid="schema-tree-search"]').setValue(text)
  await flushPromises()
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listSourceTables.mockResolvedValue(sampleTables)
  api.listSourceColumns.mockResolvedValue(productColumns)
  document.body.innerHTML = ''
})

describe('SchemaTree: structure (US-16)', () => {
  it('loads the tables once and shows datasource → schemas with their table counts', async () => {
    const w = await mountTree()

    expect(api.listSourceTables).toHaveBeenCalledTimes(1)
    expect(api.listSourceTables).toHaveBeenCalledWith(1, {}, expect.any(AbortSignal))
    expect(labels(w, 'datasource')).toEqual(['示例库（只读）'])
    expect(labels(w, 'schema')).toEqual(['archive', 'sample'])
    expect(node(w, 'schema', 'sample').text()).toContain('5')
    // Two schemas: both start closed.
    expect(labels(w, 'table')).toEqual([])
  })

  it('opening a schema lists its tables and views; views are marked', async () => {
    const w = await mountTree()
    await click(w, 'schema', 'sample')

    expect(labels(w, 'table')).toEqual(['feedback', 'products', 'regions', 'sales_orders', 'slow_view'])
    expect(node(w, 'table', 'slow_view').find('[data-test="view-badge"]').text()).toBe('视图')
    expect(node(w, 'table', 'products').find('[data-test="view-badge"]').exists()).toBe(false)
  })

  it('a single schema starts open', async () => {
    api.listSourceTables.mockResolvedValue({
      items: sampleTables.items.filter((t) => t.schema === 'sample'),
      total: 5,
      truncated: false,
    } satisfies SourceTableList)
    const w = await mountTree()
    expect(labels(w, 'table')).toHaveLength(5)
  })

  it('opening a table loads its columns once, each with its type', async () => {
    const w = await mountTree()
    await click(w, 'schema', 'sample')
    await click(w, 'table', 'products')

    expect(api.listSourceColumns).toHaveBeenCalledWith(1, { schema: 'sample', table: 'products' })
    expect(labels(w, 'column')).toEqual(productColumns.map((c) => c.name))
    const types = w.findAll('[data-test="column-type"]')
    expect(types.map((t) => t.text())).toEqual(['文本', '文本', '文本', '小数', '布尔', '日期', '文本', '未知类型'])
    expect(types[7].attributes('title')).toBe('jsonb')

    // Close and open again: no new request.
    await click(w, 'table', 'products')
    await click(w, 'table', 'products')
    expect(api.listSourceColumns).toHaveBeenCalledTimes(1)
  })

  it('a failed column request shows the error and leaves the table closed, so it can be retried', async () => {
    const err = new ApiError(404, { code: 'NOT_FOUND', message: '表不存在', requestId: 'r1' })
    api.listSourceColumns.mockRejectedValueOnce(err)
    const w = await mountTree()
    await click(w, 'schema', 'sample')
    await click(w, 'table', 'products')

    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(labels(w, 'column')).toEqual([])

    await click(w, 'table', 'products')
    expect(api.listSourceColumns).toHaveBeenCalledTimes(2)
    expect(labels(w, 'column')).toHaveLength(productColumns.length)
  })
})

describe('SchemaTree: search by table name (US-16)', () => {
  it('filters tables case-insensitively, opens the schemas that match, and sends no request', async () => {
    const w = await mountTree()
    await search(w, '  ORDER ')

    expect(labels(w, 'schema')).toEqual(['archive', 'sample'])
    expect(labels(w, 'table')).toEqual(['sales_orders_2024', 'sales_orders'])
    expect(api.listSourceTables).toHaveBeenCalledTimes(1)
  })

  it('drops schemas without a match', async () => {
    const w = await mountTree()
    await search(w, 'view')
    expect(labels(w, 'schema')).toEqual(['sample'])
    expect(labels(w, 'table')).toEqual(['slow_view'])
  })

  it('no match: says so; clearing the search shows everything again', async () => {
    const w = await mountTree()
    await search(w, 'nothing')
    expect(w.get('[data-testid="schema-tree-no-match"]').text()).toBe('没有名称包含「nothing」的表')
    expect(w.find('.el-tree').exists()).toBe(false)

    await search(w, '')
    expect(labels(w, 'schema')).toEqual(['archive', 'sample'])
  })

  it('treats % and _ as plain characters', async () => {
    const w = await mountTree()
    await search(w, 'sales_')
    expect(labels(w, 'table')).toEqual(['sales_orders_2024', 'sales_orders'])
    await search(w, '%')
    expect(w.find('[data-testid="schema-tree-no-match"]').exists()).toBe(true)
  })
})

describe('SchemaTree: select', () => {
  it('clicking a table or view emits select; schemas and columns do not', async () => {
    const w = await mountTree()
    await click(w, 'schema', 'sample')
    await click(w, 'table', 'slow_view')
    await click(w, 'table', 'products')
    await click(w, 'column', 'unit_price')

    expect(w.emitted('select')).toEqual([
      [{ schema: 'sample', name: 'slow_view', type: 'VIEW' }],
      [{ schema: 'sample', name: 'products', type: 'TABLE' }],
    ])
  })

  it('highlights the selected table', async () => {
    const w = await mountTree({ selected: { schema: 'sample', name: 'products' } })
    await click(w, 'schema', 'sample')
    expect(node(w, 'table', 'products').classes()).toContain('is-selected')
    expect(node(w, 'table', 'regions').classes()).not.toContain('is-selected')
  })

  it('clicking a column emits select-column with table and column metadata without emitting select (US-34)', async () => {
    const w = await mountTree()
    await click(w, 'schema', 'sample')
    await click(w, 'table', 'products')
    await click(w, 'column', 'unit_price')
    await click(w, 'column', '备注 note')

    expect(w.emitted('select')).toEqual([[{ schema: 'sample', name: 'products', type: 'TABLE' }]])
    expect(w.emitted('select-column')).toEqual([
      [
        {
          table: { schema: 'sample', name: 'products', type: 'TABLE' },
          column: productColumns[3],
        },
      ],
      [
        {
          table: { schema: 'sample', name: 'products', type: 'TABLE' },
          column: productColumns[6],
        },
      ],
    ])
  })
})

describe('SchemaTree: states', () => {
  it('no tables: shows the empty text from the parent', async () => {
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false } satisfies SourceTableList)
    const w = await mountTree({ emptyText: '还没有同步元数据' })
    expect(w.get('[data-testid="schema-tree-empty"]').text()).toBe('还没有同步元数据')
    expect(w.find('.el-tree').exists()).toBe(false)
  })

  it('a truncated sync is pointed out', async () => {
    api.listSourceTables.mockResolvedValue({ ...sampleTables, truncated: true })
    const w = await mountTree()
    expect(w.get('[data-testid="schema-tree-truncated"]').text()).toBe('表数超过上限，只同步了前 6 张表')
  })

  it('a failed table request shows the error with its request ID and a retry button', async () => {
    api.listSourceTables.mockRejectedValueOnce(
      new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器内部错误', requestId: 'req-9' }),
    )
    const w = await mountTree()
    expect(w.get('[data-testid="schema-tree-error"]').text()).toContain('服务器内部错误')
    expect(w.get('[data-testid="request-id"]').text()).toBe('req-9')

    await w.get('[data-testid="schema-tree-retry"]').trigger('click')
    await flushPromises()
    expect(labels(w, 'schema')).toEqual(['archive', 'sample'])
  })

  it('reload() fetches the tables again and forgets loaded columns', async () => {
    const w = await mountTree()
    await click(w, 'schema', 'sample')
    await click(w, 'table', 'products')
    api.listSourceTables.mockResolvedValue({ items: [sampleTables.items[2]], total: 1, truncated: false })

    await (w.vm as unknown as { reload: () => Promise<void> }).reload()
    await flushPromises()
    expect(api.listSourceTables).toHaveBeenCalledTimes(2)
    expect(labels(w, 'table')).toEqual(['products'])
    await click(w, 'table', 'products')
    expect(api.listSourceColumns).toHaveBeenCalledTimes(2)
  })

  it('another datasource: clears the search and loads its tables', async () => {
    const w = await mountTree()
    await search(w, 'order')
    await w.setProps({ datasource: { id: 2, name: '另一个库' } })
    await flushPromises()

    expect(api.listSourceTables).toHaveBeenLastCalledWith(2, {}, expect.any(AbortSignal))
    expect((w.get('input[data-testid="schema-tree-search"]').element as HTMLInputElement).value).toBe('')
    expect(labels(w, 'datasource')).toEqual(['另一个库'])
  })
})

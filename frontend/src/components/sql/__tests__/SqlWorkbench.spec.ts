import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { Datasource } from '../../../api/types'
import { productColumns, productsPreview, sampleTables } from '../../../test/fixtures/metadata'
import SqlWorkbench from '../SqlWorkbench.vue'
import { SQL_MAX_LENGTH } from '../sqlError'

// CodeMirror 6 measures text ranges during layout; jsdom omits Range client rect APIs.
beforeAll(() => {
  const emptyRect = () =>
    ({ top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0, x: 0, y: 0, toJSON: () => ({}) }) as DOMRect
  if (typeof Range !== 'undefined') {
    if (!Range.prototype.getBoundingClientRect) {
      Range.prototype.getBoundingClientRect = emptyRect
    }
    if (!Range.prototype.getClientRects) {
      Range.prototype.getClientRects = () => ({ length: 0, item: () => null, [Symbol.iterator]: [][Symbol.iterator] }) as unknown as DOMRectList
    }
  }
})

const api = vi.hoisted(() => ({
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => api)

const ui = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))

const PG_DS: Pick<Datasource, 'id' | 'name' | 'type'> = {
  id: 1,
  name: 'PG 示例库',
  type: 'POSTGRESQL',
}

const MYSQL_DS: Pick<Datasource, 'id' | 'name' | 'type'> = {
  id: 2,
  name: 'MySQL 示例库',
  type: 'MYSQL',
}

async function clickTreeNode(w: VueWrapper, kind: string, label: string): Promise<void> {
  const found = w
    .findAll(`[data-test="node-${kind}"]`)
    .find((n) => n.get('.schema-tree__label').text() === label)
  if (!found) throw new Error(`no ${kind} node ${label}`)
  const content = found.element.closest('.el-tree-node__content') as HTMLElement | null
  if (!content) throw new Error('no node content')
  content.click()
  await flushPromises()
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listSourceTables.mockResolvedValue(sampleTables)
  api.listSourceColumns.mockResolvedValue(productColumns)
  document.body.innerHTML = ''
})

describe('SqlWorkbench: schema insertion and dialect switching (US-34)', () => {
  it('inserts schema.table and dialect-quoted columns for PostgreSQL', async () => {
    const sql = ref('SELECT ')
    const wrapper = mount(SqlWorkbench, {
      props: {
        datasource: PG_DS,
        modelValue: sql.value,
        'onUpdate:modelValue': (v: string) => {
          sql.value = v
          void wrapper.setProps({ modelValue: v })
        },
      },
      attachTo: document.body,
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-dialect-badge"]').text()).toBe('PostgreSQL')
    await clickTreeNode(wrapper, 'schema', 'sample')
    await clickTreeNode(wrapper, 'table', 'products')
    // Clicking table expands columns and inserts schema.table at cursor (start of doc by default;
    // move cursor after inserting or verify content).
    expect(sql.value).toContain('"sample".products')

    await clickTreeNode(wrapper, 'column', 'unit_price')
    await clickTreeNode(wrapper, 'column', '备注 note')
    expect(sql.value).toContain('unit_price')
    expect(sql.value).toContain('"备注 note"')

    wrapper.unmount()
  })

  it('formats MySQL table and column insertions with backticks and updates dialect badge', async () => {
    const sql = ref('')
    const wrapper = mount(SqlWorkbench, {
      props: {
        datasource: MYSQL_DS,
        modelValue: sql.value,
        'onUpdate:modelValue': (v: string) => {
          sql.value = v
          void wrapper.setProps({ modelValue: v })
        },
      },
      attachTo: document.body,
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-dialect-badge"]').text()).toBe('MySQL')
    await clickTreeNode(wrapper, 'schema', 'sample')
    await clickTreeNode(wrapper, 'table', 'products')
    expect(sql.value).toBe('products')

    await clickTreeNode(wrapper, 'column', '备注 note')
    expect(sql.value).toBe('products `备注 note`')

    wrapper.unmount()
  })
})

describe('SqlWorkbench: toolbar, dry-run, preview table, and errors (US-34)', () => {
  it('enforces blank and 20000-char limits and emits dry-run on button click', async () => {
    const wrapper = mount(SqlWorkbench, {
      props: { datasource: PG_DS, modelValue: '   ' },
      attachTo: document.body,
    })
    await flushPromises()

    const runBtn = wrapper.get('[data-testid="sql-dry-run"]')
    expect(runBtn.attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="sql-char-count"]').text()).toBe(`3 / ${SQL_MAX_LENGTH}`)

    await wrapper.setProps({ modelValue: 'SELECT * FROM sample.products' })
    expect(runBtn.attributes('disabled')).toBeUndefined()
    await runBtn.trigger('click')
    expect(wrapper.emitted('dry-run')).toEqual([['SELECT * FROM sample.products']])

    const oversized = `SELECT '${'a'.repeat(SQL_MAX_LENGTH)}'`
    await wrapper.setProps({ modelValue: oversized })
    expect(wrapper.find('[data-testid="sql-length-warning"]').exists()).toBe(true)
    expect(runBtn.attributes('disabled')).toBeDefined()

    // Ctrl/Cmd + Enter shortcut also emits dry-run when valid.
    await wrapper.setProps({ modelValue: 'SELECT 1' })
    await wrapper.get('.cm-content').trigger('keydown', { key: 'Enter', ctrlKey: true })
    expect(wrapper.emitted('dry-run')?.at(-1)).toEqual(['SELECT 1'])

    wrapper.unmount()
  })

  it('renders inferred column summary and PreviewTable inside the definite-height result container', async () => {
    const wrapper = mount(SqlWorkbench, {
      props: {
        datasource: PG_DS,
        modelValue: 'SELECT * FROM sample.products',
        result: productsPreview,
      },
      attachTo: document.body,
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-result-summary"]').text()).toContain('返回 3 行 · 6 列')
    const chips = wrapper.findAll('[data-testid="sql-inferred-column"]')
    expect(chips).toHaveLength(6)
    expect(chips[0].text()).toContain('product_code')
    expect(chips[0].text()).toContain('文本')
    expect(chips[2].text()).toContain('unit_price')
    expect(chips[2].text()).toContain('小数')

    expect(wrapper.find('[data-testid="preview-table"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="truncated-notice"]').exists()).toBe(true)

    wrapper.unmount()
  })

  it('displays SQL_PARSE_ERROR / SQL_NOT_ALLOWED / QUERY_FAILED with line highlights and clears on edit', async () => {
    const sql = 'SELECT\n  pg_sleep(1)\nFROM sample.products'
    const notAllowed = new ApiError(422, {
      code: 'SQL_NOT_ALLOWED',
      message: 'SQL 不满足安全要求',
      requestId: 'req-sec-1',
      details: { reason: 'FUNCTION_NOT_ALLOWED', function: 'pg_sleep', line: 2, column: 3 },
    })

    const wrapper = mount(SqlWorkbench, {
      props: {
        datasource: PG_DS,
        modelValue: sql,
        error: notAllowed,
      },
      attachTo: document.body,
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-error-panel"]').text()).toContain('SQL 不满足安全要求')
    expect(wrapper.get('[data-testid="request-id"]').text()).toBe('req-sec-1')
    expect(wrapper.get('[data-testid="sql-error-location"]').text()).toBe('第 2 行，第 3 列')
    expect(wrapper.get('[data-testid="sql-error-detail"]').text()).toContain('pg_sleep')
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('2')

    // Editing SQL dismisses stale error highlight and emits clear-error.
    await clickTreeNode(wrapper, 'schema', 'sample')
    await clickTreeNode(wrapper, 'table', 'regions')
    await nextTick()

    expect(wrapper.find('[data-testid="sql-error-panel"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('')
    expect(wrapper.emitted('clear-error')).toHaveLength(1)

    // QUERY_FAILED with PG position derives line and re-highlights.
    const queryFailed = new ApiError(502, {
      code: 'QUERY_FAILED',
      message: 'column "bad_col" does not exist',
      requestId: 'req-qf-2',
      details: { dbCode: '42703', position: 10 },
    })
    await wrapper.setProps({ modelValue: 'SELECT\n  bad_col\nFROM sample.products', error: queryFailed })
    await nextTick()

    expect(wrapper.get('[data-testid="sql-error-location"]').text()).toBe('第 2 行，第 3 列')
    expect(wrapper.get('[data-testid="sql-error-detail"]').text()).toContain('42703')
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('2')

    // SQL_PARSE_ERROR highlights the failing line too.
    const parseErr = new ApiError(422, {
      code: 'SQL_PARSE_ERROR',
      message: 'SQL 解析失败',
      requestId: 'req-parse-2',
      details: { line: 3, column: 6 },
    })
    await wrapper.setProps({ error: parseErr })
    await nextTick()
    expect(wrapper.get('[data-testid="sql-error-panel"]').text()).toContain('SQL 解析失败')
    expect(wrapper.get('[data-testid="sql-error-location"]').text()).toBe('第 3 行，第 6 列')
    expect(wrapper.get('[data-testid="sql-editor"]').attributes('data-error-line')).toBe('3')

    wrapper.unmount()
  })
})

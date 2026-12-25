// Unit tests for ReportDesignGrid.vue (#536):
// grid rendering, coordinate labels, selection, text editing via formula bar & inline double-click,
// row/column toolbar actions, readonly & boundary disabled states, error cell highlighting,
// live parent coordinate badges, and plain-text XSS safety.
import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import type { ReportTemplate } from '../../api/types'
import ReportDesignGrid from '../ReportDesignGrid.vue'

let wrapper: VueWrapper

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

function sampleTemplate(): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 3,
    columnCount: 4,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '<b>标题</b>' } },
      {
        id: 'c-a2',
        row: 2,
        column: 1,
        expand: 'DOWN',
        content: { type: 'GROUP', sourceId: 's1', fieldId: 105, direction: 'ASC' },
      },
      {
        id: 'c-c3',
        row: 3,
        column: 3,
        leftParent: { mode: 'CELL', cellId: 'c-a2' },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
      },
    ],
  }
}

describe('ReportDesignGrid (#536)', () => {
  it('renders column/row headers, cell text as plain text (no v-html), parent badges and error highlight', () => {
    wrapper = mount(ReportDesignGrid, {
      props: {
        template: sampleTemplate(),
        selection: { row: 1, column: 1 },
        errorCellIds: new Set(['c-c3']),
      },
    })

    const colHeaders = wrapper.findAll('th[data-col-header]').map((th) => th.text())
    expect(colHeaders).toEqual(['A', 'B', 'C', 'D'])
    const rowHeaders = wrapper.findAll('th[data-row-header]').map((th) => th.text())
    expect(rowHeaders).toEqual(['1', '2', '3'])
    expect(wrapper.get('[data-test="grid-dimensions"]').text()).toBe('3 行 × 4 列')

    // XSS safety: HTML tags in text cell are escaped, never injected as elements.
    const a1 = wrapper.get('td[data-coord="A1"]')
    expect(a1.get('[data-test="cell-text"]').text()).toBe('<b>标题</b>')
    expect(a1.find('b').exists()).toBe(false)

    // Explicit CELL leftParent badge resolves to current parent coordinate A2 and errorCellIds marks red.
    const c3 = wrapper.get('td[data-coord="C3"]')
    expect(c3.get('[data-test="cell-parent-badge"]').text()).toBe('← A2')
    expect(c3.classes()).toContain('report-design-grid__cell--error')
    expect(c3.classes()).toContain('report-design-grid__cell--bound')
  })

  it('selects cells on click and edits text via formula bar or inline double-click', async () => {
    wrapper = mount(ReportDesignGrid, {
      props: {
        template: sampleTemplate(),
        selection: { row: 1, column: 2 },
      },
    })

    // Click C1 emits select
    await wrapper.get('td[data-coord="C1"]').trigger('click')
    expect(wrapper.emitted('select')?.[0]).toEqual([{ row: 1, column: 3 }])

    // Formula bar input emits edit-text on current selection (B1)
    const barInput = wrapper.get('input[data-test="text-editor-input"]')
    await barInput.setValue('表头B')
    expect(wrapper.emitted('edit-text')?.[0]).toEqual([{ row: 1, column: 2 }, '表头B'])

    // Double-click empty cell B1 opens inline input and commits on Enter
    await wrapper.get('td[data-coord="B1"]').trigger('dblclick')
    await nextTick()
    const inline = wrapper.get('input[data-test="inline-text-input"]')
    await inline.setValue('双击文字')
    await inline.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('edit-text')?.[1]).toEqual([{ row: 1, column: 2 }, '双击文字'])

    // Double-clicking a DIFFERENT cell (D2) keeps inline edit open after parent updates selection
    await wrapper.get('td[data-coord="D2"]').trigger('dblclick')
    await wrapper.setProps({ selection: { row: 2, column: 4 } })
    await nextTick()
    const inlineOther = wrapper.get('input[data-test="inline-text-input"]')
    await inlineOther.setValue('另一格文字')
    await inlineOther.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('edit-text')?.[2]).toEqual([{ row: 2, column: 4 }, '另一格文字'])
  })

  it('emits row/column insert, delete and clear-cell events from toolbar buttons', async () => {
    wrapper = mount(ReportDesignGrid, {
      props: {
        template: sampleTemplate(),
        selection: { row: 2, column: 1 },
      },
    })

    await wrapper.get('[data-test="insert-row-above"]').trigger('click')
    await wrapper.get('[data-test="insert-row-below"]').trigger('click')
    await wrapper.get('[data-test="delete-row"]').trigger('click')
    await wrapper.get('[data-test="insert-col-left"]').trigger('click')
    await wrapper.get('[data-test="insert-col-right"]').trigger('click')
    await wrapper.get('[data-test="delete-col"]').trigger('click')
    await wrapper.get('[data-test="clear-cell"]').trigger('click')

    expect(wrapper.emitted('insert-row-above')?.[0]).toEqual([2])
    expect(wrapper.emitted('insert-row-below')?.[0]).toEqual([2])
    expect(wrapper.emitted('delete-row')?.[0]).toEqual([2])
    expect(wrapper.emitted('insert-column-left')?.[0]).toEqual([1])
    expect(wrapper.emitted('insert-column-right')?.[0]).toEqual([1])
    expect(wrapper.emitted('delete-column')?.[0]).toEqual([1])
    expect(wrapper.emitted('clear-cell')?.[0]).toEqual([{ row: 2, column: 1 }])
  })

  it('disables destructive actions at 1x1 minimum and disables all editing in readonly mode', () => {
    wrapper = mount(ReportDesignGrid, {
      props: {
        template: { templateVersion: 1, rowCount: 1, columnCount: 1, sources: [], cells: [] },
        selection: { row: 1, column: 1 },
      },
    })
    expect(wrapper.get('[data-test="delete-row"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="delete-col"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="clear-cell"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()

    wrapper = mount(ReportDesignGrid, {
      props: {
        template: sampleTemplate(),
        selection: { row: 1, column: 1 },
        readonly: true,
      },
    })
    for (const testId of [
      'insert-row-above',
      'insert-row-below',
      'delete-row',
      'insert-col-left',
      'insert-col-right',
      'delete-col',
      'clear-cell',
    ]) {
      expect(wrapper.get(`[data-test="${testId}"]`).attributes('disabled')).toBeDefined()
    }
    expect(wrapper.get('input[data-test="text-editor-input"]').attributes('disabled')).toBeDefined()
  })

  it('re-syncs formula bar text back to model value when parent rejects edit (e.g. MAX_CELLS reached)', async () => {
    wrapper = mount(ReportDesignGrid, {
      props: {
        template: sampleTemplate(),
        selection: { row: 1, column: 2 }, // B1 is empty
      },
    })
    const input = wrapper.get('input[data-test="text-editor-input"]')
    await input.setValue('被拒绝的输入')
    expect(wrapper.emitted('edit-text')?.[0]).toEqual([{ row: 1, column: 2 }, '被拒绝的输入'])
    // Parent did not update props.template -> nextTick re-sync clears stale text
    await nextTick()
    expect((input.element as HTMLInputElement).value).toBe('')
  })

  it('safely renders malformed cells with missing content in readonly mode without throwing', () => {
    const malformed = {
      templateVersion: 1 as const,
      rowCount: 2,
      columnCount: 2,
      sources: [],
      cells: [{ id: 'c-bad', row: 1, column: 1 } as unknown as ReportTemplate['cells'][number]],
    }
    wrapper = mount(ReportDesignGrid, {
      props: {
        template: malformed,
        selection: { row: 1, column: 1 },
        readonly: true,
      },
    })
    expect(wrapper.get('td[data-coord="A1"]').text()).toContain('[不支持的格子]')
    expect(wrapper.get('[data-test="selected-type"]').text()).toBe('未知类型')
  })
})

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

  it('emits row/column insert, delete and clear-cells events from toolbar buttons', async () => {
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
    expect(wrapper.emitted('clear-cells')?.[0]).toEqual([{ top: 2, left: 1, bottom: 2, right: 1 }])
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

describe('merged cells, ranges and widths (#567)', () => {
  // A1:C1 title, A2 quarter expanding right, B3 sum following it.
  const template: ReportTemplate = {
    templateVersion: 1,
    rowCount: 3,
    columnCount: 4,
    columnWidths: [{ column: 2, width: 90 }, { column: 3, width: 90 }],
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: [
      { id: 'title', row: 1, column: 1, columnSpan: 3, style: { align: 'CENTER' }, content: { type: 'TEXT', text: '标题' } },
      { id: 'quarter', row: 2, column: 1, expand: 'RIGHT', content: { type: 'GROUP', sourceId: 's1', fieldId: 102 } },
      {
        id: 'sum',
        row: 3,
        column: 2,
        upParent: { mode: 'CELL', cellId: 'quarter' },
        style: { numberFormat: { type: 'PERCENT' } },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
      },
    ],
  }
  type Coord = { row: number; column: number }
  function mountGrid(selection: Coord, rangeEnd: Coord | null = null, readonly = false): void {
    wrapper = mount(ReportDesignGrid, { props: { template, selection, rangeEnd, readonly } })
  }
  const td = (coord: string) => wrapper.get(`td[data-coord="${coord}"]`)
  const button = (test: string) => wrapper.get(`[data-test="${test}"]`)
  const disabled = (test: string) => button(test).attributes('disabled') !== undefined
  const press = (key: string, shiftKey = false) => button('grid-table-container').trigger('keydown', { key, shiftKey })
  const last = (event: string) => wrapper.emitted(event)?.at(-1)

  it('shows merged cells, widths, number formats, alignment, the direction and the up parent', () => {
    mountGrid({ row: 1, column: 1 })
    expect(td('A1').attributes('colspan')).toBe('3')
    expect(wrapper.find('td[data-coord="B1"]').exists()).toBe(false)
    expect(wrapper.findAll('tr[data-row-index="1"] td')).toHaveLength(2)
    expect(button('selected-coord').text()).toBe('A1:C1')
    expect(td('A1').get('[data-test="cell-text"]').attributes('style')).toContain('center')
    expect(td('A2').text()).toContain('→分组')
    expect(td('B3').get('[data-test="cell-format-badge"]').text()).toBe('0.0%')
    expect(td('B3').get('[data-test="cell-up-parent-badge"]').text()).toBe('↑ A2')
    expect(wrapper.findAll('col').map((c) => c.attributes('style'))).toEqual(
      [44, 132, 90, 90, 132].map((width) => `width: ${width}px;`),
    )
  })

  it('selects a range by Shift+click, Shift+arrow keys and dragging', async () => {
    mountGrid({ row: 2, column: 1 }, { row: 2, column: 2 })
    expect(button('selected-coord').text()).toBe('A2:B2')
    expect(wrapper.findAll('.report-design-grid__cell--in-range').map((c) => c.attributes('data-coord'))).toEqual(['A2', 'B2'])
    await td('C3').trigger('click', { shiftKey: true })
    expect(last('extend-selection')).toEqual([{ row: 3, column: 3 }])
    await press('ArrowDown', true)
    expect(last('extend-selection')).toEqual([{ row: 3, column: 2 }])
    expect(wrapper.emitted('select')).toBeUndefined()

    await td('B3').trigger('mousedown', { button: 0 })
    await td('B3').trigger('mouseenter', { buttons: 1 })
    await td('D2').trigger('mouseenter', { buttons: 1 })
    expect(button('selected-coord').text()).toBe('B2:D3')
    expect(wrapper.emitted('select')).toBeUndefined()
    window.dispatchEvent(new MouseEvent('mouseup'))
    expect(last('select')).toEqual([{ row: 3, column: 2 }])
    expect(last('extend-selection')).toEqual([{ row: 2, column: 4 }])
    const count = wrapper.emitted('extend-selection')!.length
    await td('D3').trigger('mouseenter', { buttons: 0 })
    expect(wrapper.emitted('extend-selection')).toHaveLength(count)
  })

  it('a drag ends where it was when the pointer comes back with the button released', async () => {
    mountGrid({ row: 1, column: 1 })
    await td('B2').trigger('mousedown', { button: 0 })
    await td('B3').trigger('mouseenter', { buttons: 1 })
    // Released outside the window: no mouseup.
    await td('D3').trigger('mouseenter', { buttons: 0 })
    expect(wrapper.emitted('select')).toEqual([[{ row: 2, column: 2 }]])
    expect(wrapper.emitted('extend-selection')).toEqual([[{ row: 3, column: 2 }]])
    await td('D2').trigger('mouseenter', { buttons: 1 })
    expect(wrapper.findAll('.report-design-grid__cell--in-range')).toHaveLength(0)
  })

  it('clears the whole range by the button and the keys, also when the active cell is empty', async () => {
    mountGrid({ row: 3, column: 1 }, { row: 2, column: 2 })
    const range = { top: 2, left: 1, bottom: 3, right: 2 }
    await button('clear-cell').trigger('click')
    await press('Delete')
    await press('Backspace')
    expect(wrapper.emitted('clear-cells')).toEqual([[range], [range], [range]])
    wrapper.unmount()
    mountGrid({ row: 2, column: 2 }, { row: 2, column: 4 })
    expect(disabled('clear-cell')).toBe(true)
    await press('Delete')
    expect(wrapper.emitted('clear-cells')).toBeUndefined()
  })

  it('arrow keys step over a merged cell; headers find a cell of that column alone', async () => {
    mountGrid({ row: 1, column: 1 })
    await press('ArrowRight')
    expect(last('select')).toEqual([{ row: 1, column: 4 }])
    await wrapper.get('th[data-col-header="C"]').trigger('click')
    expect(last('select')).toEqual([{ row: 2, column: 3 }])
    await wrapper.setProps({ selection: { row: 2, column: 2 } })
    await press('ArrowUp')
    expect(last('select')).toEqual([{ row: 1, column: 1 }])
  })

  it('offers merging and splitting where there is something to do', async () => {
    mountGrid({ row: 1, column: 1 })
    expect(disabled('merge-cells')).toBe(true)
    await button('split-cells').trigger('click')
    expect(last('split-cells')).toEqual([{ top: 1, left: 1, bottom: 1, right: 3 }])
    wrapper.unmount()
    mountGrid({ row: 2, column: 1 }, { row: 3, column: 2 })
    expect(disabled('split-cells')).toBe(true)
    await button('merge-cells').trigger('click')
    expect(last('merge-cells')).toEqual([{ top: 2, left: 1, bottom: 3, right: 2 }])
    wrapper.unmount()
    mountGrid({ row: 1, column: 1 }, { row: 2, column: 2 }, true)
    expect([disabled('merge-cells'), disabled('split-cells')]).toEqual([true, true])
  })

  it('sets the width of the selected columns', async () => {
    const input = () => wrapper.getComponent({ name: 'ElInputNumber' })
    mountGrid({ row: 2, column: 2 }, { row: 2, column: 3 })
    expect(button('column-width-label').text()).toBe('B～C 列宽')
    expect(input().props('modelValue')).toBe(90)
    input().vm.$emit('change', 120, 90)
    expect(last('set-column-width')).toEqual([2, 3, 120])
    input().vm.$emit('change', undefined, 90)
    expect(last('set-column-width')).toEqual([2, 3, null])
    wrapper.unmount()
    mountGrid({ row: 1, column: 1 })
    expect(input().props()).toMatchObject({ modelValue: undefined, placeholder: '不同' })
  })

  it('inserts next to a merged cell or range, not into it', async () => {
    mountGrid({ row: 1, column: 1 })
    await button('insert-col-right').trigger('click')
    expect(last('insert-column-right')).toEqual([3])
    wrapper.unmount()
    mountGrid({ row: 2, column: 1 }, { row: 3, column: 1 })
    await button('insert-row-below').trigger('click')
    expect(last('insert-row-below')).toEqual([3])
  })
})

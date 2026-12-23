import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { ElPagination, ElTable } from 'element-plus'
import type { CellValue, ResultColumn } from '../../../api/types'
import { tableDetailTruncated } from '../../../test/fixtures/queryResults'
import DataTable from '../DataTable.vue'
import type { ChartInteraction } from '../interaction'

const columns: ResultColumn[] = [
  { key: 'c0', kind: 'COLUMN', fieldId: 1, label: '序号', dataType: 'INTEGER' },
  { key: 'c1', kind: 'COLUMN', fieldId: 2, label: '名称', dataType: 'STRING' },
]
/** 120 rows: 序号 1..120, 名称 r1..r120; every 10th 序号 empty. */
const rows: CellValue[][] = Array.from({ length: 120 }, (_, i) => [(i + 1) % 10 === 0 ? null : i + 1, `r${i + 1}`])

function mountTable(props: Partial<InstanceType<typeof DataTable>['$props']> = {}) {
  return mount(DataTable, { props: { columns, rows, pageSize: 20, truncated: false, ...props }, attachTo: document.body })
}

const bodyRows = (w: ReturnType<typeof mountTable>) => w.findAll('.el-table__body tbody tr')
const firstCells = (w: ReturnType<typeof mountTable>) => bodyRows(w).map((r) => r.findAll('td')[0].text())

afterEach(() => {
  document.body.innerHTML = ''
})

describe('DataTable (US-42)', () => {
  it('shows the first page and the page sizes 20 / 50 / 100', async () => {
    const w = mountTable()
    await flushPromises()
    expect(bodyRows(w)).toHaveLength(20)
    expect(firstCells(w).slice(0, 3)).toEqual(['1', '2', '3'])
    expect(w.findComponent(ElPagination).props('pageSizes')).toEqual([20, 50, 100])
    expect(w.findComponent(ElPagination).props('total')).toBe(120)
  })

  it('starts with the page size from the spec, and lets the user change it', async () => {
    const w = mountTable({ pageSize: 50 })
    await flushPromises()
    expect(bodyRows(w)).toHaveLength(50)

    w.findComponent(ElPagination).vm.$emit('update:page-size', 100)
    await flushPromises()
    expect(bodyRows(w)).toHaveLength(100)

    w.findComponent(ElPagination).vm.$emit('update:current-page', 2)
    await flushPromises()
    expect(bodyRows(w)).toHaveLength(20)
    expect(firstCells(w)[0]).toBe('101')
  })

  it('sorts all fetched rows on a header click, empty cells last, and goes back to page 1', async () => {
    const w = mountTable()
    await flushPromises()
    w.findComponent(ElPagination).vm.$emit('update:current-page', 3)
    await flushPromises()

    w.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c0', order: 'descending' })
    await flushPromises()
    expect(firstCells(w).slice(0, 3)).toEqual(['119', '118', '117'])
    expect(w.findComponent(ElPagination).props('currentPage')).toBe(1)

    w.findComponent(ElPagination).vm.$emit('update:current-page', 6)
    await flushPromises()
    expect(firstCells(w).slice(-1)).toEqual(['—'])

    w.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c0', order: null })
    await flushPromises()
    expect(firstCells(w).slice(0, 2)).toEqual(['1', '2'])
  })

  it('keeps the sort on the same column (by key) when new data reorders columns, clears it when the column is dropped', async () => {
    const w = mountTable({ truncated: true })
    await flushPromises()
    w.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c0', order: 'descending' })
    await flushPromises()

    // Same columns, swapped: still sorted by 序号 (c0), now the second cell.
    const swapped = [columns[1], columns[0]]
    await w.setProps({ columns: swapped, rows: rows.map(([a, b]) => [b, a]) })
    await flushPromises()
    expect(bodyRows(w).slice(0, 2).map((r) => r.findAll('td')[1].text())).toEqual(['119', '118'])

    // c0 gone: sort cleared (fetched order), no hint.
    await w.setProps({ columns: [columns[1]], rows: rows.map(([, b]) => [b]) })
    await flushPromises()
    expect(firstCells(w).slice(0, 2)).toEqual(['r1', 'r2'])
    expect(w.find('[data-testid="sort-hint"]').exists()).toBe(false)
  })

  it('forgets the sort when its column goes, so the column comes back unsorted (PR #112 review)', async () => {
    const w = mountTable({ truncated: true })
    await flushPromises()
    w.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c0', order: 'descending' })
    await flushPromises()

    await w.setProps({ columns: [columns[1]], rows: rows.map(([, b]) => [b]) })
    await flushPromises()
    await w.setProps({ columns, rows })
    await flushPromises()
    // Fetched order, no arrow on the header, no hint.
    expect(firstCells(w).slice(0, 2)).toEqual(['1', '2'])
    expect(w.findAll('.el-table__header th.descending, .el-table__header th.ascending')).toHaveLength(0)
    expect(w.find('[data-testid="sort-hint"]').exists()).toBe(false)
  })

  it('clicking a header sorts too', async () => {
    const w = mountTable()
    await flushPromises()
    await w.findAll('.el-table__header th')[0].trigger('click')
    await flushPromises()
    expect(firstCells(w).slice(0, 2)).toEqual(['1', '2'])
    await w.findAll('.el-table__header th')[0].trigger('click')
    await flushPromises()
    expect(firstCells(w).slice(0, 2)).toEqual(['119', '118'])
  })

  it('offers no header sort on UNKNOWN columns (#19)', async () => {
    const w = mountTable({ columns: tableDetailTruncated.columns, rows: tableDetailTruncated.rows })
    await flushPromises()
    const headers = w.findAll('.el-table__header th')
    const unknown = tableDetailTruncated.columns.findIndex((c) => c.dataType === 'UNKNOWN')
    expect(unknown).toBeGreaterThanOrEqual(0)
    expect(headers[unknown].find('.caret-wrapper').exists()).toBe(false)
    expect(headers[0].find('.caret-wrapper').exists()).toBe(true)

    const before = firstCells(w)
    await headers[unknown].trigger('click')
    await flushPromises()
    expect(firstCells(w)).toEqual(before)
    // Even if el-table reported it, the sort is ignored.
    w.findComponent(ElTable).vm.$emit('sort-change', { prop: tableDetailTruncated.columns[unknown].key, order: 'ascending' })
    await flushPromises()
    expect(firstCells(w)).toEqual(before)
    expect(w.find('[data-testid="sort-hint"]').exists()).toBe(false)
  })

  it('drops the sort when new data turns its column into UNKNOWN', async () => {
    const w = mountTable({ truncated: true })
    await flushPromises()
    await w.findAll('.el-table__header th')[0].trigger('click')
    await w.findAll('.el-table__header th')[0].trigger('click')
    await flushPromises()
    expect(firstCells(w).slice(0, 2)).toEqual(['119', '118'])

    const unknownFirst: ResultColumn[] = [{ ...columns[0], dataType: 'UNKNOWN' }, columns[1]]
    await w.setProps({ columns: unknownFirst, rows: rows.map(([, b]) => [null, b]) })
    await flushPromises()
    expect(bodyRows(w).slice(0, 2).map((r) => r.findAll('td')[1].text())).toEqual(['r1', 'r2'])
    expect(w.findAll('.el-table__header th.descending, .el-table__header th.ascending')).toHaveLength(0)
    expect(w.find('[data-testid="sort-hint"]').exists()).toBe(false)
  })

  it('says the sort covers only the fetched rows when the result was truncated', async () => {
    const w = mountTable({ truncated: true })
    await flushPromises()
    expect(w.find('[data-testid="sort-hint"]').exists()).toBe(false)
    w.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c1', order: 'ascending' })
    await flushPromises()
    expect(w.get('[data-testid="sort-hint"]').text()).toBe('排序只针对已取回的 120 行')

    const complete = mountTable({ truncated: false })
    complete.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c1', order: 'ascending' })
    await flushPromises()
    expect(complete.find('[data-testid="sort-hint"]').exists()).toBe(false)
  })

  it('formats cells and shows text as text, never as HTML', async () => {
    const w = mountTable({ columns: tableDetailTruncated.columns, rows: tableDetailTruncated.rows })
    await flushPromises()
    const first = bodyRows(w)[0].findAll('td').map((td) => td.text())
    expect(first).toEqual(['华南', '2026-01-03', '<b>加急</b>', '[不支持的类型]'])
    expect(w.find('.el-table__body b').exists()).toBe(false)
  })

  it('emits `rendered` once mounted and again for new data, with the rows already in the DOM', async () => {
    const w = mountTable()
    await flushPromises()
    expect(w.emitted('rendered')).toHaveLength(1)

    let rowsWhenRendered = -1
    await w.setProps({
      rows: rows.slice(0, 5),
      onRendered: () => {
        rowsWhenRendered = bodyRows(w).length
      },
    })
    await flushPromises()
    expect(w.emitted('rendered')).toHaveLength(2)
    expect(rowsWhenRendered).toBe(5)
  })
})

describe('DataTable server sort mode (US-42 editor)', () => {
  const aggColumns: ResultColumn[] = [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额（求和）', dataType: 'DECIMAL', aggregation: 'SUM' },
  ]
  const aggRows: CellValue[][] = [
    ['华南', 7650.25],
    ['华东', 12890.5],
    ['华北', 9800],
  ]

  it('emits spec Sort on header click without client-side sorting or truncated client-sort hint', async () => {
    const w = mountTable({
      columns: aggColumns,
      rows: aggRows,
      truncated: true,
      sortMode: 'server',
    })
    await flushPromises()

    await w.findAll('.el-table__header th')[1].trigger('click')
    await flushPromises()
    expect(w.emitted('sort-change')?.[0]).toEqual([{ fieldId: 104, aggregation: 'SUM', direction: 'ASC' }])
    // Rows stay in server-returned order (not re-sorted client-side), and no fetched-rows hint.
    expect(firstCells(w)).toEqual(['华南', '华东', '华北'])
    expect(w.find('[data-testid="sort-hint"]').exists()).toBe(false)

    await w.findAll('.el-table__header th')[1].trigger('click')
    await flushPromises()
    expect(w.emitted('sort-change')?.[1]).toEqual([{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }])

    await w.findAll('.el-table__header th')[1].trigger('click')
    await flushPromises()
    expect(w.emitted('sort-change')?.[2]).toEqual([null])
  })

  it('reflects activeSort on the header arrow without emitting a spurious sort-change', async () => {
    const w = mountTable({
      columns: aggColumns,
      rows: aggRows,
      sortMode: 'server',
      activeSort: { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
    })
    await flushPromises()
    expect(w.findAll('.el-table__header th')[1].classes()).toContain('descending')
    expect(w.emitted('sort-change')).toBeUndefined()
  })

  it('does not sort or emit on UNKNOWN columns in server mode', async () => {
    const w = mountTable({
      columns: tableDetailTruncated.columns,
      rows: tableDetailTruncated.rows,
      truncated: true,
      sortMode: 'server',
    })
    await flushPromises()
    const unknownIndex = tableDetailTruncated.columns.findIndex((c) => c.dataType === 'UNKNOWN')
    await w.findAll('.el-table__header th')[unknownIndex].trigger('click')
    await flushPromises()
    expect(w.emitted('sort-change')).toBeUndefined()
  })

  it('aligns canSort with columnToSort in server mode: unmapped columns and measures without aggregation are not sortable', async () => {
    const unmappedColumns: ResultColumn[] = [
      { key: 'd0', kind: 'DIMENSION', label: '无字段ID列', dataType: 'STRING' },
      { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '无聚合度量', dataType: 'DECIMAL' },
      { key: 'm1', kind: 'MEASURE', fieldId: 104, label: '金额（求和）', dataType: 'DECIMAL', aggregation: 'SUM' },
    ]
    const w = mountTable({
      columns: unmappedColumns,
      rows: [['华东', 100, 100]],
      sortMode: 'server',
    })
    await flushPromises()
    const headers = w.findAll('.el-table__header th')
    expect(headers[0].find('.caret-wrapper').exists()).toBe(false)
    expect(headers[1].find('.caret-wrapper').exists()).toBe(false)
    expect(headers[2].find('.caret-wrapper').exists()).toBe(true)

    await headers[0].trigger('click')
    await headers[1].trigger('click')
    await flushPromises()
    expect(w.emitted('sort-change')).toBeUndefined()
  })
})

describe('DataTable clicks (US-64)', () => {
  // 名称 (c1) can be clicked except in the first row; "r3" is selected.
  const interaction: ChartInteraction = {
    isClickable: (p) => p.kind === 'cell' && p.columnKey === 'c1' && p.row !== 0,
    isSelected: (p) => p.kind === 'cell' && p.row === 2,
  }
  const cellAt = (w: ReturnType<typeof mountTable>, row: number, column: number) => bodyRows(w)[row].findAll('td')[column]
  const point = (row: number) => ({ kind: 'cell', row, columnKey: 'c1' })

  afterEach(() => vi.restoreAllMocks())

  it('without interaction: no buttons, no classes, no events', async () => {
    const w = mountTable()
    await flushPromises()
    expect(w.find('td [role="button"]').exists()).toBe(false)
    expect(w.html()).not.toContain('data-table__cell--')
    await cellAt(w, 1, 1).trigger('click')
    expect(w.emitted('point-click')).toBeUndefined()
  })

  it('marks clickable and selected cells, and emits clicks on the clickable ones', async () => {
    const w = mountTable({ interaction })
    await flushPromises()
    expect(cellAt(w, 0, 1).classes()).not.toContain('data-table__cell--clickable')
    expect(cellAt(w, 1, 0).classes()).not.toContain('data-table__cell--clickable')
    expect(cellAt(w, 1, 1).classes()).toContain('data-table__cell--clickable')
    expect(cellAt(w, 1, 1).classes()).not.toContain('data-table__cell--selected')
    expect(cellAt(w, 2, 1).classes()).toContain('data-table__cell--selected')
    expect(cellAt(w, 1, 1).get('[role="button"]').attributes('aria-pressed')).toBe('false')
    expect(cellAt(w, 2, 1).get('[role="button"]').attributes('aria-pressed')).toBe('true')

    for (const [row, column] of [[0, 1], [1, 0], [1, 1]]) await cellAt(w, row, column).trigger('click')
    expect(w.emitted('point-click')).toEqual([[point(1)]])
  })

  it('works from the keyboard: Enter and Space, once per key press', async () => {
    const w = mountTable({ interaction })
    await flushPromises()
    const button = cellAt(w, 1, 1).get('[role="button"]')
    expect(button.attributes('tabindex')).toBe('0')
    await button.trigger('keydown', { key: 'Enter' })
    await button.trigger('keydown', { key: ' ' })
    await button.trigger('keydown', { key: 'Enter', repeat: true })
    await button.trigger('keydown', { key: 'a' })
    expect(w.emitted('point-click')).toEqual([[point(1)], [point(1)]])
  })

  it('gives blank cells a name and a visible area, only while they can be clicked', async () => {
    const blankRows: CellValue[][] = [[1, 'r1'], [2, ''], [3, '  '], [4, 'r4']]
    const w = mountTable({ rows: blankRows, interaction })
    await flushPromises()
    const button = (row: number) => cellAt(w, row, 1).get('[role="button"]')
    expect([1, 2, 3].map((row) => button(row).attributes('aria-label'))).toEqual(['空字符串', '空白字符', undefined])
    expect([1, 2, 3].map((row) => button(row).classes().includes('data-table__blank'))).toEqual([true, true, false])
    await button(1).trigger('keydown', { key: 'Enter' })
    expect(w.emitted('point-click')).toEqual([[point(1)]])

    await w.setProps({ interaction: null })
    expect(w.find('.data-table__blank').exists()).toBe(false)
    expect(w.find('td [aria-label]').exists()).toBe(false)
  })

  it('reports the row of the result, not of the sorted page', async () => {
    const w = mountTable({ interaction })
    await flushPromises()
    w.findComponent(ElTable).vm.$emit('sort-change', { prop: 'c0', order: 'descending' })
    await flushPromises()
    w.findComponent(ElPagination).vm.$emit('update:current-page', 2)
    await flushPromises()
    const text = cellAt(w, 0, 1).text()
    await cellAt(w, 0, 1).trigger('click')
    expect(w.emitted('point-click')).toEqual([[point(Number(text.slice(1)) - 1)]])
    expect(text).not.toBe('r1')
  })

  it('does not take dragging over the text (to copy it) for a click', async () => {
    const w = mountTable({ interaction })
    await flushPromises()
    vi.spyOn(window, 'getSelection').mockReturnValue({ type: 'Range' } as Selection)
    await cellAt(w, 1, 1).trigger('click')
    expect(w.emitted('point-click')).toBeUndefined()
  })
})

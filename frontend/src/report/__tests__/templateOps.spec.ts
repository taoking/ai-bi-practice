import { describe, expect, it } from 'vitest'
import type { DatasetField, ReportCell, ReportTemplate } from '../../api/types'
import { cellTypeLabel, createEmptyTemplate, describeCellContent } from '../gridModel'
import {
  addSource,
  addSourceFilter,
  changeSourceDataset,
  countCellsUsingSource,
  defaultFieldFor,
  defaultSourceOf,
  formatCellSummary,
  formatCellSummaryWithSource,
  isBoundContent,
  removeSource,
  sourceNameOf,
  selectableFieldsFor,
  setCellContentKind,
  uniqueSourceName,
  updateAggregateOptions,
  updateBoundCellField,
  updateBoundCellSource,
  updateCellExpand,
  updateCellParent,
  updateDetailSorts,
  updateGroupOptions,
  updateSourceFilters,
  updateSourceName,
  updateTextCellValue,
  usableReportFields,
  MAX_SOURCE_FILTERS,
} from '../templateOps'

const FIELDS: DatasetField[] = [
  { id: 101, columnName: 'order_id', displayName: '订单号', dataType: 'STRING', role: 'DIMENSION', ordinal: 1, hidden: false },
  { id: 102, columnName: 'order_date', displayName: '日期', dataType: 'DATE', role: 'DIMENSION', ordinal: 2, hidden: false },
  { id: 104, columnName: 'region', displayName: '区域', dataType: 'STRING', role: 'DIMENSION', ordinal: 3, hidden: false },
  { id: 105, columnName: 'city', displayName: '城市', dataType: 'STRING', role: 'DIMENSION', ordinal: 4, hidden: false },
  { id: 107, columnName: 'customer_name', displayName: '客户', dataType: 'STRING', role: 'DIMENSION', ordinal: 5, hidden: false },
  { id: 110, columnName: 'amount', displayName: '金额', dataType: 'DECIMAL', role: 'MEASURE', defaultAggregation: 'SUM', ordinal: 6, hidden: false },
  { id: 111, columnName: 'raw_blob', displayName: '未知列', dataType: 'UNKNOWN', role: 'DIMENSION', ordinal: 7, hidden: false },
  { id: 112, columnName: 'internal_flag', displayName: '隐藏列', dataType: 'STRING', role: 'DIMENSION', ordinal: 8, hidden: true },
]

const lookup = (datasetId: number) => (datasetId === 1 ? FIELDS : undefined)

describe('templateOps: field filtering, source lifecycle & filter editing', () => {
  it('excludes hidden and UNKNOWN fields from usableReportFields, but keeps currently bound field in selectableFieldsFor', () => {
    expect(usableReportFields(FIELDS).map((f) => f.id)).toEqual([101, 102, 104, 105, 107, 110])
    expect(selectableFieldsFor(FIELDS, 112).map((f) => f.id)[0]).toBe(112)
    expect(selectableFieldsFor(FIELDS, 111).map((f) => f.id)[0]).toBe(111)
  })

  it('adds, renames, filters, switches dataset and removes source while cleaning bound cells and resetting child parents', () => {
    let tpl: ReportTemplate = createEmptyTemplate(5, 5)
    const sel = { row: 1, column: 1 }

    // Add first source
    const r1 = addSource(tpl, { name: ' 订单 ', datasetId: 1 }, sel)
    expect(r1.blockedReason).toBeUndefined()
    expect(r1.template.sources).toEqual([{ id: 's1', name: '订单', datasetId: 1, filters: [] }])
    tpl = r1.template

    // Up to 10 sources, the same dataset as often as wanted
    let ten = tpl
    for (let i = 2; i <= 10; i++) ten = addSource(ten, { name: `来源 ${i}`, datasetId: 1 }, sel).template
    expect(ten.sources.map((s) => s.id)).toEqual(['s1', 's2', 's3', 's4', 's5', 's6', 's7', 's8', 's9', 's10'])
    expect(addSource(ten, { name: '第十一个', datasetId: 2 }, sel).blockedReason).toContain('最多添加 10 个')

    // Rename validation (NUL, empty)
    expect(updateSourceName(tpl, 's1', '坏\0名', sel).blockedReason).toContain('空字符')
    expect(updateSourceName(tpl, 's1', '   ', sel).blockedReason).toContain('请输入')
    tpl = updateSourceName(tpl, 's1', '本月订单', sel).template
    expect(tpl.sources[0].name).toBe('本月订单')

    // Add filter
    tpl = addSourceFilter(tpl, 's1', FIELDS[2], sel).template
    expect(tpl.sources[0].filters).toEqual([{ fieldId: 104, operator: 'EQ', values: [] }])
    // UNKNOWN field rejected as filter
    expect(addSourceFilter(tpl, 's1', FIELDS[6], sel).blockedReason).toContain('未知类型')

    // Bind A3 (GROUP) and B4 (TEXT referencing A3)
    tpl = setCellContentKind(tpl, { row: 3, column: 1 }, 'GROUP', { sourceId: 's1', field: FIELDS[3] }).template
    const a3Id = tpl.cells.find((c) => c.row === 3 && c.column === 1)!.id
    tpl = setCellContentKind(tpl, { row: 4, column: 2 }, 'TEXT').template
    tpl = updateTextCellValue(tpl, { row: 4, column: 2 }, '小计').template
    tpl = updateCellParent(tpl, { row: 4, column: 2 }, 'left', { mode: 'CELL', cellId: a3Id }).template

    expect(countCellsUsingSource(tpl, 's1')).toEqual({
      count: 1,
      cellIds: [a3Id],
      coords: ['A3'],
    })

    // Switching dataset clears filters and bound cells, resetting B4's leftParent to AUTO
    const switched = changeSourceDataset(tpl, 's1', 2, sel)
    expect(switched.template.sources[0].datasetId).toBe(2)
    expect(switched.template.sources[0].filters).toEqual([])
    expect(switched.removedCellCoords).toEqual(['A3'])
    expect(switched.resetParents).toHaveLength(1)
    expect(switched.resetParents[0].cellLabel).toBe('B4')
    expect(switched.template.cells.find((c) => c.row === 4 && c.column === 2)?.leftParent).toEqual({
      mode: 'AUTO',
    })

    // Remove source from original template clears source + bound cell + resets parent
    const removed = removeSource(tpl, 's1', sel)
    expect(removed.template.sources).toEqual([])
    expect(removed.removedCellCoords).toEqual(['A3'])
    expect(removed.resetParents).toHaveLength(1)
  })

  it('enforces the 20-filter limit in addSourceFilter and updateSourceFilters', () => {
    let tpl = addSource(createEmptyTemplate(4, 4), { name: '订单', datasetId: 1 }, { row: 1, column: 1 }).template
    const twentyFilters = Array.from({ length: MAX_SOURCE_FILTERS }, () => ({
      fieldId: 104,
      operator: 'EQ' as const,
      values: ['华东'],
    }))
    const filled = updateSourceFilters(tpl, 's1', twentyFilters, { row: 1, column: 1 })
    expect(filled.blockedReason).toBeUndefined()
    tpl = filled.template
    expect(tpl.sources[0].filters).toHaveLength(MAX_SOURCE_FILTERS)

    // 21st filter is blocked by both addSourceFilter and updateSourceFilters
    expect(addSourceFilter(tpl, 's1', FIELDS[2], { row: 1, column: 1 }).blockedReason).toContain(
      `最多配置 ${MAX_SOURCE_FILTERS} 条`,
    )
    expect(
      updateSourceFilters(tpl, 's1', [...twentyFilters, { fieldId: 104, operator: 'EQ', values: [] }], {
        row: 1,
        column: 1,
      }).blockedReason,
    ).toContain(`最多配置 ${MAX_SOURCE_FILTERS} 条`)
  })
})

describe('templateOps: cell bindings, detail sorts, expand, leftParent and display summaries', () => {
  it('configures GROUP (date timeGrain + direction), DETAIL (sorts), VALUE, AGGREGATE and formats readable labels', () => {
    let tpl = addSource(createEmptyTemplate(5, 5), { name: '订单', datasetId: 1 }, { row: 1, column: 1 }).template

    // A3: GROUP on date field auto-sets timeGrain DAY
    tpl = setCellContentKind(tpl, { row: 3, column: 1 }, 'GROUP', { sourceId: 's1', field: FIELDS[1] }).template
    let a3 = tpl.cells.find((c) => c.row === 3 && c.column === 1)!
    expect(a3.expand).toBe('DOWN')
    expect(a3.content).toEqual({ type: 'GROUP', sourceId: 's1', fieldId: 102, timeGrain: 'DAY', direction: 'ASC' })

    // Change to MONTH DESC
    tpl = updateGroupOptions(tpl, { row: 3, column: 1 }, { timeGrain: 'MONTH', direction: 'DESC' }).template
    a3 = tpl.cells.find((c) => c.row === 3 && c.column === 1)!
    expect(formatCellSummary(tpl, a3, lookup)).toBe('↓分组 · 日期(按月) 降')

    // Change GROUP field to string city -> drops timeGrain
    tpl = updateBoundCellField(tpl, { row: 3, column: 1 }, 105, FIELDS[3]).template
    a3 = tpl.cells.find((c) => c.row === 3 && c.column === 1)!
    expect(a3.content).toEqual({ type: 'GROUP', sourceId: 's1', fieldId: 105, direction: 'DESC' })
    expect(formatCellSummary(tpl, a3, lookup)).toBe('↓分组 · 城市 降')

    // B3: DETAIL with 2 sorts
    tpl = setCellContentKind(tpl, { row: 3, column: 2 }, 'DETAIL', { sourceId: 's1', field: FIELDS[0] }).template
    tpl = updateDetailSorts(tpl, { row: 3, column: 2 }, [
      { fieldId: 102, direction: 'ASC' },
      { fieldId: 101, direction: 'DESC' },
    ]).template
    const b3 = tpl.cells.find((c) => c.row === 3 && c.column === 2)!
    expect(b3.expand).toBe('DOWN')
    expect(b3.content).toEqual({
      type: 'DETAIL',
      sourceId: 's1',
      fieldId: 101,
      sorts: [
        { fieldId: 102, direction: 'ASC' },
        { fieldId: 101, direction: 'DESC' },
      ],
    })
    expect(formatCellSummary(tpl, b3, lookup)).toBe('↓明细 · 订单号')

    // More than 3 sorts blocked
    expect(
      updateDetailSorts(tpl, { row: 3, column: 2 }, [
        { fieldId: 101, direction: 'ASC' },
        { fieldId: 102, direction: 'ASC' },
        { fieldId: 104, direction: 'ASC' },
        { fieldId: 105, direction: 'ASC' },
      ]).blockedReason,
    ).toContain('最多配置 3 个')

    // C3: VALUE
    tpl = setCellContentKind(tpl, { row: 3, column: 3 }, 'VALUE', { sourceId: 's1', field: FIELDS[4] }).template
    const c3 = tpl.cells.find((c) => c.row === 3 && c.column === 3)!
    expect(c3.expand).toBeUndefined()
    expect(formatCellSummary(tpl, c3, lookup)).toBe('取值 · 客户')

    // E4: AGGREGATE on amount -> defaults to SUM; switching field to customer_name adjusts aggregation to COUNT_DISTINCT
    tpl = setCellContentKind(tpl, { row: 4, column: 5 }, 'AGGREGATE', { sourceId: 's1', field: FIELDS[5] }).template
    let e4 = tpl.cells.find((c) => c.row === 4 && c.column === 5)!
    expect(formatCellSummary(tpl, e4, lookup)).toBe('求和 · 金额')
    tpl = updateAggregateOptions(tpl, { row: 4, column: 5 }, 'AVG').template
    e4 = tpl.cells.find((c) => c.row === 4 && c.column === 5)!
    expect(formatCellSummary(tpl, e4, lookup)).toBe('平均 · 金额')
    tpl = updateBoundCellField(tpl, { row: 4, column: 5 }, 107, FIELDS[4]).template
    e4 = tpl.cells.find((c) => c.row === 4 && c.column === 5)!
    expect(e4.content).toEqual({ type: 'AGGREGATE', sourceId: 's1', fieldId: 107, aggregation: 'COUNT_DISTINCT' })
    expect(formatCellSummary(tpl, e4, lookup)).toBe('去重计数 · 客户')

    // Fallback label when dataset fields are not loaded
    expect(formatCellSummary(tpl, e4, undefined)).toBe('去重计数 · 字段 #107')
  })

  it('names formula cells and does not take them for bound ones (#587)', () => {
    const cell: ReportCell = { id: 'c-e3', row: 3, column: 5, content: { type: 'FORMULA', expression: '{c-c3} * 2' } }
    expect(isBoundContent(cell.content)).toBe(false)
    expect(cellTypeLabel(cell.content)).toBe('公式格')
    expect(describeCellContent(cell)).toBe('公式')
    const template = { ...createEmptyTemplate(5, 5), cells: [cell] }
    expect(formatCellSummary(template, cell, lookup)).toBe('=#REF! * 2')
    template.cells.push({ id: 'c-c3', row: 4, column: 27, content: { type: 'TEXT', text: '' } })
    expect(formatCellSummary(template, cell, lookup)).toBe('=AA4 * 2')
    expect(describeCellContent(cell, template)).toBe('=AA4 * 2')
    cell.content = { type: 'FORMULA', expression: ' \n' }
    expect(formatCellSummary(template, cell, lookup)).toBe('（空公式）')
  })

  it('resets dependent CELL leftParents when changing an expanding cell to non-expanding or toggling expand to NONE', () => {
    let tpl = addSource(createEmptyTemplate(5, 5), { name: '订单', datasetId: 1 }, { row: 1, column: 1 }).template
    tpl = setCellContentKind(tpl, { row: 3, column: 1 }, 'GROUP', { sourceId: 's1', field: FIELDS[3] }).template
    const a3Id = tpl.cells.find((c) => c.row === 3 && c.column === 1)!.id
    tpl = setCellContentKind(tpl, { row: 4, column: 5 }, 'AGGREGATE', { sourceId: 's1', field: FIELDS[5] }).template
    tpl = updateCellParent(tpl, { row: 4, column: 5 }, 'left', { mode: 'CELL', cellId: a3Id }).template

    const res = updateCellExpand(tpl, { row: 3, column: 1 }, 'NONE')
    expect(res.resetParents).toHaveLength(1)
    expect(res.resetParents[0].cellLabel).toBe('E4')
    expect(res.template.cells.find((c) => c.row === 4 && c.column === 5)?.leftParent).toEqual({ mode: 'AUTO' })
  })

  it('does not borrow defaults.field type when switching kind of a cell with a different or dangling fieldId', () => {
    // Existing VALUE cell points to dangling/unmatched fieldId 999 while defaults.field is DATE (102)
    const tpl: ReportTemplate = {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        {
          id: 'c-a3',
          row: 3,
          column: 1,
          content: { type: 'VALUE', sourceId: 's1', fieldId: 999 },
        },
      ],
    }

    // Switching to GROUP must keep fieldId 999 and NOT assign timeGrain from mismatched DATE defaults.field
    const asGroup = setCellContentKind(tpl, { row: 3, column: 1 }, 'GROUP', {
      sourceId: 's1',
      field: FIELDS[1], // DATE field 102
    }).template
    const groupCell = asGroup.cells[0]
    expect(groupCell.content).toEqual({ type: 'GROUP', sourceId: 's1', fieldId: 999, direction: 'ASC' })
    expect('timeGrain' in groupCell.content).toBe(false)

    // Switching to AGGREGATE with mismatched STRING defaults.field must keep fieldId 999 and not use mismatched field's rules
    const asAgg = setCellContentKind(tpl, { row: 3, column: 1 }, 'AGGREGATE', {
      sourceId: 's1',
      field: FIELDS[0], // STRING field 101
    }).template
    expect(asAgg.cells[0].content).toEqual({
      type: 'AGGREGATE',
      sourceId: 's1',
      fieldId: 999,
      aggregation: 'SUM',
    })
  })

  it('changing what a cell is keeps its merge, parents and alignment; a text has no number format (#567)', () => {
    const cell: ReportTemplate['cells'][number] = {
      id: 'c',
      row: 2,
      column: 2,
      rowSpan: 2,
      columnSpan: 2,
      leftParent: { mode: 'NONE' },
      upParent: { mode: 'NONE' },
      style: { align: 'CENTER', numberFormat: { type: 'PERCENT' } },
      content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
    }
    const tpl: ReportTemplate = {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [cell],
    }
    const at = { row: 2, column: 2 }
    const field = { sourceId: 's1', field: FIELDS[5] }
    const value = setCellContentKind(tpl, at, 'VALUE', field).template
    expect(value.cells[0]).toEqual({ ...cell, content: { type: 'VALUE', sourceId: 's1', fieldId: 110 } })
    expect(setCellContentKind(tpl, at, 'TEXT').template.cells[0]).toEqual({
      ...cell,
      style: { align: 'CENTER' },
      content: { type: 'TEXT', text: '' },
    })
    expect(setCellContentKind(tpl, at, 'GROUP', field).template.cells[0]).toMatchObject({ rowSpan: 2, expand: 'DOWN' })
  })

  it('expanding the other way resets who followed it, and its own parent of the wrong direction (#567)', () => {
    const group = { type: 'GROUP' as const, sourceId: 's1', fieldId: 105 }
    const tpl: ReportTemplate = {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        { id: 'region', row: 3, column: 1, expand: 'DOWN', content: group },
        { id: 'city', row: 3, column: 2, expand: 'DOWN', leftParent: { mode: 'CELL', cellId: 'region' }, content: group },
        { id: 'sub', row: 4, column: 3, leftParent: { mode: 'CELL', cellId: 'city' }, content: { type: 'TEXT', text: '小计' } },
      ],
    }
    const at = { row: 3, column: 2 }
    const right = updateCellExpand(tpl, at, 'RIGHT')
    expect(right.template.cells[1]).toMatchObject({ expand: 'RIGHT', leftParent: { mode: 'AUTO' } })
    expect(right.template.cells[2].leftParent).toEqual({ mode: 'AUTO' })
    expect(right.resetParents.map((r) => [r.cellLabel, r.axis, r.removedParentLabel])).toEqual([
      ['B3', 'left', 'A3'],
      ['C4', 'left', 'B3'],
    ])
    expect(formatCellSummary(right.template, right.template.cells[1], lookup)).toBe('→分组 · 城市')

    // Now something follows it upwards; a DETAIL only expands down, which takes that away again.
    const followed = updateCellParent(right.template, { row: 4, column: 3 }, 'up', { mode: 'CELL', cellId: 'city' }).template
    expect(followed.cells[2].upParent).toEqual({ mode: 'CELL', cellId: 'city' })
    const detail = setCellContentKind(followed, at, 'DETAIL', { sourceId: 's1', field: FIELDS[3] })
    expect(detail.template.cells[1].expand).toBe('DOWN')
    expect(detail.template.cells[2]).not.toHaveProperty('upParent')
    expect(detail.resetParents).toMatchObject([{ cellLabel: 'C4', axis: 'up' }])

    // AUTO is not written out for up parents.
    const auto = updateCellParent(followed, { row: 4, column: 3 }, 'up', { mode: 'AUTO' }).template
    expect(auto.cells[2]).not.toHaveProperty('upParent')
  })

  it.each([
    ['changing the dataset', (t: ReportTemplate) => changeSourceDataset(t, 's1', 2, { row: 1, column: 1 })],
    ['removing the source', (t: ReportTemplate) => removeSource(t, 's1', { row: 1, column: 1 })],
  ])('%s clears its cells but keeps their merges (#567)', (_name, change) => {
    const group = { type: 'GROUP' as const, sourceId: 's1', fieldId: 105 }
    const res = change({
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        { id: 'quarter', row: 2, column: 1, columnSpan: 2, expand: 'RIGHT', style: { align: 'CENTER' }, content: group },
        { id: 'city', row: 3, column: 1, expand: 'DOWN', content: group },
        { id: 'note', row: 4, column: 1, upParent: { mode: 'CELL', cellId: 'quarter' }, content: { type: 'TEXT', text: '注' } },
      ],
    })
    expect(res.template.cells).toEqual([
      { id: 'quarter', row: 2, column: 1, columnSpan: 2, style: { align: 'CENTER' }, content: { type: 'TEXT', text: '' } },
      { id: 'note', row: 4, column: 1, content: { type: 'TEXT', text: '注' } },
    ])
    expect(res.removedCellCoords).toEqual(['A2', 'A3'])
    expect(res.resetParents).toMatchObject([{ cellLabel: 'A4', axis: 'up', removedParentLabel: 'A2' }])
  })
})

describe('templateOps: several sources (#592)', () => {
  const template: ReportTemplate = {
    ...createEmptyTemplate(4, 4),
    sources: [
      { id: 'cur', name: '本月', datasetId: 1 },
      { id: 'prev', name: '上月', datasetId: 1 },
      { id: 'r', name: '区域表', datasetId: 2 },
    ],
    cells: [
      { id: 'c1', row: 2, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 'cur', fieldId: 102, timeGrain: 'MONTH', direction: 'DESC' } },
      { id: 'c2', row: 2, column: 2, content: { type: 'AGGREGATE', sourceId: 'cur', fieldId: 110, aggregation: 'AVG' } },
    ],
  }

  it('numbers the name of a dataset that is added again, within the limit', () => {
    expect(uniqueSourceName('订单', template.sources)).toBe('订单')
    expect(uniqueSourceName('本月', template.sources)).toBe('本月 2')
    const long = '长'.repeat(70)
    const first = uniqueSourceName(long, [])
    expect(first).toHaveLength(64)
    const second = uniqueSourceName(long, [{ id: 's', name: first, datasetId: 1 }])
    expect(second).toBe(`${'长'.repeat(62)} 2`)
  })

  it('keeps field, grain and aggregation when a cell goes to another source of the same dataset', () => {
    const next = updateBoundCellSource(template, { row: 2, column: 1 }, 'prev', FIELDS[0]).template
    expect(next.cells[0].content).toEqual({ ...template.cells[0].content, sourceId: 'prev' })
    const sum = updateBoundCellSource(template, { row: 2, column: 2 }, 'prev', FIELDS[0]).template
    expect(sum.cells[1].content).toEqual({ ...template.cells[1].content, sourceId: 'prev' })
    // Another dataset has other fields.
    const other = updateBoundCellSource(template, { row: 2, column: 2 }, 'r', FIELDS[5]).template
    expect(other.cells[1].content).toEqual({ type: 'AGGREGATE', sourceId: 'r', fieldId: 110, aggregation: 'SUM' })
  })

  it('names the source of a cell only when there are several', () => {
    expect(formatCellSummaryWithSource(template, template.cells[1], lookup)).toBe('平均 · 金额（本月）')
    const single = { ...template, sources: [template.sources[0]] }
    expect(formatCellSummaryWithSource(single, template.cells[1], lookup)).toBe('平均 · 金额')
    expect(sourceNameOf(template, { id: 't', row: 1, column: 1, content: { type: 'TEXT', text: '' } })).toBeUndefined()
  })

  it('new cells get the first source whose fields can be read', () => {
    expect(defaultSourceOf(template, lookup)?.id).toBe('cur')
    expect(defaultSourceOf(template, (id) => (id === 2 ? FIELDS : undefined))?.id).toBe('r')
    expect(defaultSourceOf(template, () => undefined)?.id).toBe('cur')
    expect(defaultFieldFor('AGGREGATE', FIELDS)?.id).toBe(110)
    expect(defaultFieldFor('GROUP', FIELDS)?.id).toBe(101)
  })

  it('changes nothing without a field of the other dataset, but goes to the same dataset', () => {
    const blocked = updateBoundCellSource(template, { row: 2, column: 1 }, 'r')
    expect(blocked.template).toBe(template)
    expect(blocked.blockedReason).toBe('「区域表」现在没有可以选的字段，暂时不能改成这个来源')
    const same = updateBoundCellSource(template, { row: 2, column: 1 }, 'prev')
    expect(same.blockedReason).toBeUndefined()
    expect(same.template.cells[0].content).toEqual({ ...template.cells[0].content, sourceId: 'prev' })
  })
})

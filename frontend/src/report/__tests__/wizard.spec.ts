import { describe, expect, it } from 'vitest'
import type { ReportCell, ReportTemplate } from '../../api/types'
import { cellIdAllocator, cellLabel, createEmptyTemplate, findCellAt } from '../gridModel'
import { analyzeTemplateParents, PARENT_AXES } from '../parents'
import { buildCrosstab, buildGroupDetail, canShare, type Crosstab, type GroupDetail } from '../wizard/build'
import { placeBlock } from '../wizard/placeBlock'

type Sample = { name: string; template: ReportTemplate } & (
  { wizard: 'GROUP_DETAIL'; options: Omit<GroupDetail, 'source' | 'allocate'> } |
  { wizard: 'CROSSTAB'; options: Omit<Crosstab, 'source' | 'allocate'> }
)
const files = import.meta.glob<{ cases: Sample[] }>('../../../../docs/03-设计/report-samples/wizard.json', {
  eager: true, import: 'default',
})
const cases = Object.values(files)[0].cases
const source = { id: 's1', name: '订单', datasetId: 1 }
const allocate = (r: number, c: number) => 'c-' + cellLabel(r, c).toLowerCase()

describe('wizard.json (also validated by ReportSamplesTest)', () => {
  it.each(cases)('$name', (sample) => {
    const actual = sample.wizard === 'CROSSTAB'
      ? buildCrosstab({ ...sample.options, source, allocate })
      : buildGroupDetail({ ...sample.options, source, allocate })
    expect(actual).toStrictEqual(sample.template)
  })

  it('allows count shares only on aggregate rows, forces totals and uses the actual total cell IDs', () => {
    expect(canShare('COUNT', true)).toBe(false)
    expect(canShare('AVG', false)).toBe(false)
    expect(canShare('COUNT_DISTINCT', false)).toBe(false)
    const template = buildGroupDetail({
      source, allocate, groups: [{ fieldId: 105, title: '城市' }], subtotals: true, total: false,
      columns: [{ fieldId: 101, title: '订单', aggregation: 'COUNT', share: true }],
    })
    expect(template.rowCount).toBe(3)
    expect(findCellAt(template, 2, 3)?.content).toEqual({ type: 'FORMULA', expression: '{c-b2} / {c-b3}' })
    expect(findCellAt(template, 3, 2)?.content).toMatchObject({ type: 'AGGREGATE', aggregation: 'COUNT' })
    expect(findCellAt(template, 3, 3)).toBeUndefined()
  })
})

function place(before: ReportTemplate, row: number, column: number, block: ReportTemplate) {
  const placed = placeBlock(before, { row, column }, block)
  if ('error' in placed) throw new Error(placed.error)
  const next = placed.result.template
  const local = analyzeTemplateParents(block)
  const combined = analyzeTemplateParents(next)
  for (const { id } of block.cells) {
    for (const axis of PARENT_AXES) {
      expect(combined.byCellId.get(id)![axis].parent?.id).toBe(local.byCellId.get(id)![axis].parent?.id)
    }
  }
  return { next, message: placed.warnings.join('。') }
}

const empty = createEmptyTemplate()
const [detail, summary, , cross] = cases.map((c) => c.template)
function fresh(sample: Sample, before: ReportTemplate) {
  const base = { source, allocate: cellIdAllocator(before) }
  return sample.wizard === 'CROSSTAB'
    ? buildCrosstab({ ...sample.options, ...base })
    : buildGroupDetail({ ...sample.options, ...base })
}

describe('placeBlock', () => {
  it('keeps groups independent on the right and reports changed parents on the left', () => {
    const right = place(detail, 1, 6, fresh(cases[0], detail))
    expect(findCellAt(right.next, 2, 6)?.leftParent).toEqual({ mode: 'NONE' })
    expect(right.next.columnCount).toBe(10)
    const existing = place(empty, 1, 6, detail).next
    expect(place(existing, 1, 1, fresh(cases[0], existing)).message).toContain('F2 的左父格从 无 变成 B2')
  })

  it('accepts aligned crosstabs below each other but refuses a summary, detail and reverse collisions', () => {
    const bottom = place(cross, 5, 1, fresh(cases[3], cross))
    expect(findCellAt(bottom.next, 5, 3)?.upParent).toEqual({ mode: 'NONE' })
    for (const sample of [cases[0], cases[1]]) {
      expect(placeBlock(cross, { row: 5, column: 1 }, fresh(sample, cross))).toMatchObject({ error: expect.stringContaining('C 列会随 C1') })
      const existing = place(empty, 5, 1, sample.template).next
      // An AUTO aggregate could attach to the new group instead (a change requiring confirmation).
      if (sample.wizard === 'GROUP_DETAIL' && !sample.options.detailSorts) {
        expect(place(existing, 1, 1, fresh(cases[3], existing)).message).toContain('C6 的上父格从 无 变成 C1')
        findCellAt(existing, 6, 3)!.upParent = { mode: 'NONE' }
      }
      expect(placeBlock(existing, { row: 1, column: 1 }, fresh(cases[3], existing))).toHaveProperty('error')
    }
  })

  it('preserves a borrowed subtotal parent and rejects mismatched blocks and unanchored totals', () => {
    const group: ReportCell = { ...findCellAt(detail, 2, 1)!, id: 'g', row: 3 }
    const before = { ...empty, sources: [source], cells: [group, {
      ...group, id: 'child', row: 2, column: 2, leftParent: { mode: 'CELL' as const, cellId: 'g' },
    }] }
    expect(findCellAt(place(before, 1, 3, summary).next, 3, 4)?.leftParent).toEqual({ mode: 'CELL', cellId: 'c-a2' })
    const side = { ...before, cells: [group] }
    expect(placeBlock(side, { row: 1, column: 3 }, summary)).toMatchObject({ error: expect.stringContaining('扩展范围不一致') })
    expect(placeBlock({ ...before, cells: [{ ...group, row: 4 }] }, { row: 1, column: 3 }, summary))
      .toMatchObject({ error: expect.stringContaining('E4') })
  })

  it('lists lost links, formulas and parent resets without mutating the input', () => {
    const before: ReportTemplate = {
      ...empty, sources: [source, { ...source, id: 's2', name: '上月', links: [{ cellId: 'old', fieldId: 105 }] }],
      cells: [
        { ...findCellAt(detail, 2, 1)!, id: 'old' },
        { id: 'f', row: 6, column: 2, content: { type: 'FORMULA', expression: '{old}' }, leftParent: { mode: 'CELL', cellId: 'old' } },
      ],
    }
    const original = structuredClone(before)
    const { next, message } = place(before, 1, 1, summary)
    expect(message).toContain('覆盖 A1:D4 内的 1 个格子')
    expect(message).toContain('「上月」对上 A2 的关联')
    expect(message).toContain('公式（B6）对 A2 的引用失效')
    expect(message).toContain('B6 的左父格从 A2 改回自动')
    expect(next.sources[1].links).toBeUndefined()
    expect(before).toEqual(original)
  })

  it('refuses partial merges and grid overflow', () => {
    expect(placeBlock(empty, { row: 198, column: 1 }, detail)).toHaveProperty('error')
    expect(placeBlock(empty, { row: 1, column: 49 }, detail)).toHaveProperty('error')
    const merged = { ...empty, cells: [{ ...detail.cells[0], id: 'old', columnSpan: 2 }] }
    expect(placeBlock(merged, { row: 1, column: 2 }, detail)).toMatchObject({ error: expect.stringContaining('合并格') })
  })
})

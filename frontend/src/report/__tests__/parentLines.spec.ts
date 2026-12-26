// Lines from the parents of a cell (#592): which there are, and where they run.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import type { ReportTemplate } from '../../api/types'
import { cellLabel } from '../gridModel'
import { edgePath, parentEdges } from '../parentLines'
import { analyzeTemplateParents } from '../parents'
import ReportDesignGrid from '../ReportDesignGrid.vue'

const samples = import.meta.glob<{ template: ReportTemplate }>('../../../../docs/03-设计/report-samples/valid/*.json', {
  eager: true,
  import: 'default',
})
const sample = (name: string) => Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1].template

function edgesOf(template: ReportTemplate, coord: string): string[] {
  const cell = template.cells.find((c) => cellLabel(c.row, c.column) === coord)
  return parentEdges(cell, analyzeTemplateParents(template)).map(
    ({ axis, parent, child }) => `${axis} ${cellLabel(parent.row, parent.column)}>${cellLabel(child.row, child.column)}`,
  )
}

afterEach(() => vi.restoreAllMocks())

describe('parentEdges', () => {
  it('goes from the outermost parent to the cell, along both directions', () => {
    const levels = sample('links-two-levels-unmatched')
    expect(edgesOf(levels, 'D2')).toEqual(['left A2>B2', 'left B2>D2'])
    expect(edgesOf(levels, 'B2')).toEqual(['left A2>B2'])
    expect(edgesOf(levels, 'A2')).toEqual([])
    expect(edgesOf(levels, 'D3')).toEqual([]) // the total
    expect(edgesOf(levels, 'D9')).toEqual([])
  })

  it('has lines to left and up parents of a crosstab cell', () => {
    const crosstab = sample('t2-crosstab')
    const cell = crosstab.cells.find((c) => c.content.type === 'AGGREGATE')!
    const axes = new Set(parentEdges(cell, analyzeTemplateParents(crosstab)).map((e) => e.axis))
    expect(axes).toEqual(new Set(['left', 'up']))
  })

  it('ends with parents in a circle', () => {
    const group = { type: 'GROUP' as const, sourceId: 's', fieldId: 1 }
    const template: ReportTemplate = {
      templateVersion: 1, rowCount: 2, columnCount: 2, sources: [],
      cells: [
        { id: 'a', row: 1, column: 1, expand: 'DOWN', leftParent: { mode: 'CELL', cellId: 'b' }, content: group },
        { id: 'b', row: 1, column: 2, expand: 'DOWN', leftParent: { mode: 'CELL', cellId: 'a' }, content: group },
      ],
    }
    expect(edgesOf(template, 'A1')).toEqual(['left B1>A1'])
  })
})

describe('edgePath', () => {
  const box = (column: number, row: number) => ({ left: column * 100, right: column * 100 + 100, top: row * 34, bottom: row * 34 + 34 })

  it('runs in the padding of the cells it passes', () => {
    // Same row: along the bottom. Next row: down the right side of the parent first, or along the bottom to an up child.
    expect(edgePath('left', box(0, 0), box(3, 0))).toBe('M76 30H96H310')
    expect(edgePath('left', box(0, 0), box(3, 1))).toBe('M76 30H96V64H310')
    expect(edgePath('up', box(1, 0), box(1, 2))).toBe('M196 10V30V78')
    expect(edgePath('up', box(1, 0), box(2, 2))).toBe('M196 10V30H296V78')
  })

  it('reaches cells to the left and above, too', () => {
    expect(edgePath('left', box(2, 0), box(0, 1))).toBe('M276 30H296V64H90')
    expect(edgePath('left', box(1, 2), box(1, 0))).toBe('M176 98H196V24')
  })
})

describe('lines in the grid', () => {
  function mountGrid(selection: { row: number; column: number }) {
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      const [x, y] = this.dataset.col ? [Number(this.dataset.col) * 100, Number(this.dataset.row) * 34] : [0, 0]
      return new DOMRect(x + 7, y + 9, 100, 34) // the table is not at the origin of the page
    })
    const template = sample('links-two-levels-unmatched')
    return mount(ReportDesignGrid, { props: { template, selection, parentAnalysis: analyzeTemplateParents(template) } })
  }

  it('draws them for the selected cell, relative to the table', async () => {
    const wrapper = mountGrid({ row: 2, column: 4 })
    await nextTick()
    await nextTick()
    const lines = () => wrapper.findAll('[data-test="parent-line"]').map((l) => `${l.attributes('data-axis')} ${l.attributes('data-from')}>${l.attributes('data-to')} ${l.attributes('d')}`)
    expect(lines()).toEqual(['left A2>B2 M176 98H196H210', 'left B2>D2 M276 98H296H410'])

    await wrapper.setProps({ selection: { row: 2, column: 2 } })
    await nextTick()
    expect(lines()).toEqual(['left A2>B2 M176 98H196H210'])
    await wrapper.setProps({ selection: { row: 3, column: 4 } })
    await nextTick()
    expect(wrapper.find('[data-test="parent-lines"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

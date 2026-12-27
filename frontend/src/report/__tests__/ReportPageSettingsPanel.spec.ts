// Page settings panel of the report designer (#611).
import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { ElInputNumber, ElSelect } from 'element-plus'
import type { ReportPageSettings, ReportTemplate } from '../../api/types'
import { DEFAULT_PAGE } from '../pageLimits'
import { analyzeTemplateParents } from '../parents'
import ReportPageSettingsPanel from '../ReportPageSettingsPanel.vue'

let wrapper: VueWrapper

function open(page?: ReportPageSettings, readonly = false): void {
  const template: ReportTemplate = {
    templateVersion: 1,
    rowCount: 6,
    columnCount: 2,
    sources: [{ id: 's1', name: '订单', datasetId: 1 }],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } },
      { id: 'c-a3', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 1 } },
    ],
    ...(page ? { page } : {}),
  }
  wrapper = mount(ReportPageSettingsPanel, {
    props: { template, readonly, parentAnalysis: analyzeTemplateParents(template) },
  })
}
const select = (name: string) => wrapper.findAllComponents(ElSelect).find((c) => c.attributes('data-test') === name)!
const input = (name: string) => wrapper.findAllComponents(ElInputNumber).find((c) => c.attributes('data-test') === name)!
async function type(name: string, value: string): Promise<void> {
  await input(name).get('input').setValue(value)
}
const lastUpdate = () => wrapper.emitted('update')?.at(-1)?.[0]
const textOf = (name: string) => wrapper.get(`[data-test="${name}"]`).text()

afterEach(() => wrapper.unmount())

describe('ReportPageSettingsPanel', () => {
  it('shows the defaults when nothing is set', () => {
    open()
    expect(select('page-paper').props('modelValue')).toBe('A4')
    expect(select('page-orientation').props('modelValue')).toBe('LANDSCAPE')
    expect(['top', 'right', 'bottom', 'left'].map((side) => input(`page-margin-${side}`).props('modelValue'))).toEqual([10, 10, 15, 10])
    expect(textOf('page-header-auto')).toContain('现在重复第 1～2 行')
    expect(wrapper.get('[data-test="page-reset"]').attributes('disabled')).toBeDefined()
  })

  it('changes paper, orientation and one margin', async () => {
    open()
    select('page-paper').vm.$emit('change', 'A3')
    expect(lastUpdate()).toEqual({ paper: 'A3' })
    select('page-orientation').vm.$emit('change', 'PORTRAIT')
    expect(lastUpdate()).toEqual({ orientation: 'PORTRAIT' })
    await type('page-margin-top', '20')
    expect(lastUpdate()).toEqual({ margins: { ...DEFAULT_PAGE.margins, top: 20 } })
    // Out of range: the nearest one. The page number needs its place.
    await type('page-margin-bottom', '3')
    expect(lastUpdate()).toEqual({ margins: { ...DEFAULT_PAGE.margins, bottom: 10 } })
  })

  it('a cleared margin stays what it was', async () => {
    open({ margins: { top: 20, right: 10, bottom: 15, left: 10 } })
    await type('page-margin-top', '')
    expect(wrapper.emitted('update')).toBeUndefined()
    expect((input('page-margin-top').get('input').element as HTMLInputElement).value).toBe('20')
  })

  it('starts with the rows repeated automatically, and keeps them the right way round', async () => {
    open()
    select('page-header-mode').vm.$emit('change', 'ROWS')
    expect(lastUpdate()).toEqual({ headerRows: { mode: 'ROWS', from: 1, to: 2 } })
    select('page-header-mode').vm.$emit('change', 'NONE')
    expect(lastUpdate()).toEqual({ headerRows: { mode: 'NONE' } })
    wrapper.unmount()

    open({ headerRows: { mode: 'ROWS', from: 1, to: 1 } })
    await type('page-header-from', '2')
    expect(lastUpdate()).toEqual({ headerRows: { mode: 'ROWS', from: 2, to: 2 } })
    // Not after the last row of the template.
    await type('page-header-to', '9')
    expect(lastUpdate()).toEqual({ headerRows: { mode: 'ROWS', from: 1, to: 6 } })
  })

  it('says at once when the chosen rows cannot be used', () => {
    open({ headerRows: { mode: 'ROWS', from: 2, to: 3 } })
    expect(textOf('page-header-problem')).toContain('第 3 行会随 A3 向下扩展')
    wrapper.unmount()
    open({ headerRows: { mode: 'ROWS', from: 2, to: 2 } })
    expect(wrapper.find('[data-test="page-header-problem"]').exists()).toBe(false)
  })

  it('goes back to the defaults', async () => {
    open({ paper: 'A3' })
    await wrapper.get('[data-test="page-reset"]').trigger('click')
    expect(lastUpdate()).toBeNull()
  })

  it('changes nothing when it is read-only', () => {
    open({ paper: 'A3', headerRows: { mode: 'ROWS', from: 1, to: 1 } }, true)
    expect(wrapper.findAllComponents(ElSelect).every((c) => c.props('disabled'))).toBe(true)
    expect(wrapper.findAllComponents(ElInputNumber)).toHaveLength(6)
    expect(wrapper.findAllComponents(ElInputNumber).every((c) => c.props('disabled'))).toBe(true)
    expect(wrapper.get('[data-test="page-reset"]').attributes('disabled')).toBeDefined()
  })
})

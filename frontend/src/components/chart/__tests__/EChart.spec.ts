import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import type { ChartPoint } from '../../../charts/index'
import EChart from '../EChart.vue'
import type { ChartInteraction } from '../interaction'

// A fake ECharts (jsdom has no canvas): tests fire its events themselves.
const handlers: Record<string, (event: unknown) => void> = {}
const setCursorStyle = vi.fn()
const chart = {
  setOption: vi.fn(),
  resize: vi.fn(),
  dispose: vi.fn(),
  on: (event: string, fn: (event: unknown) => void) => (handlers[event] = fn),
  /** One category per 100 px. */
  convertFromPixel: vi.fn((_finder: unknown, [x, y]: number[]) => [Math.round(x / 100), y]),
  getZr: () => ({ setCursorStyle }),
}
vi.mock('../echarts', () => ({ init: () => chart }))

beforeEach(() => vi.clearAllMocks())

const option = { xAxis: {}, series: [{ type: 'line' as const, data: [1, 2, 3] }] }
function interactionOf(extra: Partial<ChartInteraction> = {}): ChartInteraction {
  return { isClickable: (p: ChartPoint) => p.kind === 'mark' && p.dataIndex !== 1, isSelected: null, series: [{ type: 'line', name: 'a' }], ...extra }
}
const onMark = (dataIndex: number) => ({ componentType: 'series', seriesIndex: 0, dataIndex })
const onLine = (x: number) => ({ componentType: 'series', seriesIndex: 2, event: { offsetX: x, offsetY: 7 } })

describe('EChart clicks (US-64)', () => {
  it('without interaction: draws the option as it is, ignores clicks and leaves the cursor alone', () => {
    const w = mount(EChart, { props: { option } })
    expect(chart.setOption.mock.calls).toEqual([[option, { notMerge: true }]])
    handlers.click(onMark(0))
    handlers.mousemove(onMark(0))
    expect(w.emitted('point-click')).toBeUndefined()
    expect(setCursorStyle).not.toHaveBeenCalled()
  })

  it('emits clicks on clickable marks only, and takes the hand cursor back on the others', () => {
    const w = mount(EChart, { props: { option, interaction: interactionOf() } })
    handlers.mousemove(onMark(0))
    expect(setCursorStyle).not.toHaveBeenCalled()
    handlers.click(onMark(0))
    handlers.click(onMark(1))
    expect(w.emitted('point-click')).toEqual([[{ kind: 'mark', seriesIndex: 0, dataIndex: 0 }]])
    handlers.mousemove(onMark(1))
    expect(setCursorStyle).toHaveBeenCalledWith('default')
  })

  it('takes the nearest category for a click on a line between its points', () => {
    const w = mount(EChart, { props: { option, interaction: interactionOf() } })
    handlers.click(onLine(230))
    expect(chart.convertFromPixel).toHaveBeenCalledWith({ seriesIndex: 2 }, [230, 7])
    expect(w.emitted('point-click')).toEqual([[{ kind: 'mark', seriesIndex: 2, dataIndex: 2 }]])
    handlers.click(onLine(120)) // category 1 cannot be clicked
    expect(w.emitted('point-click')).toHaveLength(1)
  })

  it('ignores the legend, and does not touch its cursor', () => {
    const w = mount(EChart, { props: { option, interaction: interactionOf() } })
    handlers.click({ componentType: 'legend', name: 'a' })
    handlers.mousemove({ componentType: 'legend', name: 'a' })
    expect(w.emitted('point-click')).toBeUndefined()
    expect(setCursorStyle).not.toHaveBeenCalled()
  })

  it('merges a new selection, and redraws from scratch for a new option or when clicks are turned off', async () => {
    const first = interactionOf()
    const w = mount(EChart, { props: { option, interaction: first } })
    expect(chart.setOption).toHaveBeenLastCalledWith({ ...option, series: first.series }, { notMerge: true })

    const second = interactionOf({ series: [{ type: 'line', name: 'b' }] })
    await w.setProps({ interaction: second })
    expect(chart.setOption).toHaveBeenLastCalledWith({ series: second.series })

    const nextOption = { ...option }
    await w.setProps({ option: nextOption, interaction: interactionOf({ series: second.series }) })
    expect(chart.setOption).toHaveBeenLastCalledWith({ ...nextOption, series: second.series }, { notMerge: true })

    await w.setProps({ interaction: null })
    expect(chart.setOption).toHaveBeenLastCalledWith(nextOption, { notMerge: true })
    expect(chart.setOption).toHaveBeenCalledTimes(4)
  })
})

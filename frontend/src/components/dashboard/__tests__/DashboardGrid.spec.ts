import { defineComponent, h, nextTick, onBeforeUnmount, onMounted, type PropType } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type { GridHTMLElement, GridItemHTMLElement } from 'gridstack'
import type { DashboardLayoutItem } from '../../../api/types'
import EChart from '../../chart/EChart.vue'
import DashboardGrid from '../DashboardGrid.vue'
import { appendChartToLayout } from '../layout'

// ---- Fake ECharts (same pattern as ChartContainer.spec.ts) ----
interface FakeChart {
  el: HTMLElement
  setOption: ReturnType<typeof vi.fn>
  resize: ReturnType<typeof vi.fn>
  dispose: ReturnType<typeof vi.fn>
  finish(): void
}
const charts: FakeChart[] = []

vi.mock('../../chart/echarts', () => ({
  init: (el: HTMLElement) => {
    const handlers: Record<string, (() => void)[]> = {}
    const chart: FakeChart = {
      el,
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
      finish: () => handlers.finished?.forEach((fn) => fn()),
    }
    charts.push(chart)
    return {
      ...chart,
      on: (event: string, fn: () => void) => (handlers[event] ??= []).push(fn),
    }
  },
}))

// ---- Reusable lifecycle probe component (single component per spec file for vue/one-component-per-file) ----
const LifecycleProbe = defineComponent({
  props: {
    chartId: { type: Number, required: true },
    onMount: { type: Function as PropType<(id: number) => void>, default: undefined },
    onUnmount: { type: Function as PropType<(id: number) => void>, default: undefined },
  },
  setup(props) {
    onMounted(() => props.onMount?.(props.chartId))
    onBeforeUnmount(() => props.onUnmount?.(props.chartId))
    return () => h('div', { 'data-testid': `probe-${props.chartId}` }, String(props.chartId))
  },
})

// ---- Stub ResizeObserver for jsdom 31 ----
interface ObserverRecord {
  target: Element | null
  callback: ResizeObserverCallback
  observe: ReturnType<typeof vi.fn<(el: Element) => void>>
  unobserve: ReturnType<typeof vi.fn<(el: Element) => void>>
  disconnect: ReturnType<typeof vi.fn<() => void>>
}
let observers: ObserverRecord[] = []

function stubResizeObserver(): void {
  observers = []
  vi.stubGlobal(
    'ResizeObserver',
    class {
      private record: ObserverRecord
      constructor(cb: ResizeObserverCallback) {
        const record: ObserverRecord = {
          target: null,
          callback: cb,
          observe: vi.fn<(el: Element) => void>((el: Element) => {
            record.target = el
          }),
          unobserve: vi.fn<(el: Element) => void>(),
          disconnect: vi.fn<() => void>(),
        }
        this.record = record
        observers.push(record)
      }
      observe(el: Element) {
        this.record.observe(el)
      }
      unobserve(el: Element) {
        this.record.unobserve(el)
      }
      disconnect() {
        this.record.disconnect()
      }
    },
  )
}

function getGridEl(root: HTMLElement): GridHTMLElement {
  const el = root.querySelector<GridHTMLElement>('[data-testid="dashboard-grid"]')
  if (!el) throw new Error('dashboard-grid element not found')
  return el
}

function getItemEl(root: HTMLElement, chartId: number): GridItemHTMLElement {
  const el = root.querySelector<GridItemHTMLElement>(`[data-chart-id="${chartId}"]`)
  if (!el) throw new Error(`grid item for chart ${chartId} not found`)
  return el
}

function readDataCoords(el: Element) {
  return {
    chartId: Number(el.getAttribute('data-chart-id')),
    x: Number(el.getAttribute('data-x')),
    y: Number(el.getAttribute('data-y')),
    w: Number(el.getAttribute('data-w')),
    h: Number(el.getAttribute('data-h')),
  }
}

beforeEach(() => {
  charts.length = 0
  stubResizeObserver()
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('DashboardGrid (US-61 / DB-02)', () => {
  it('renders empty slot when layout is empty and transitions cleanly when a card is added', async () => {
    const w = mount(DashboardGrid, {
      props: { modelValue: [], editable: true },
      slots: {
        empty: ({ editable }) =>
          h('span', { 'data-testid': 'custom-empty' }, editable ? '请添加图表' : '暂无内容'),
        content: ({ item }) =>
          h('div', { 'data-testid': `body-${item.chartId}` }, `chart-${item.chartId}`),
      },
      attachTo: document.body,
    })
    await flushPromises()
    expect(w.get('[data-testid="custom-empty"]').text()).toBe('请添加图表')
    expect(w.findAll('[data-testid="dashboard-grid-item"]')).toHaveLength(0)

    const appended = appendChartToLayout([], 101)
    expect(appended.ok).toBe(true)
    if (appended.ok) {
      await w.setProps({ modelValue: appended.layout })
    }
    await flushPromises()

    expect(w.find('[data-testid="dashboard-grid-empty"]').exists()).toBe(false)
    const itemEl = getItemEl(w.element, 101)
    expect(readDataCoords(itemEl)).toEqual({ chartId: 101, x: 0, y: 0, w: 6, h: 4 })
    expect(itemEl.querySelector('[data-testid="body-101"]')?.textContent).toBe('chart-101')
    w.unmount()
  })

  it('exposes stable data-* attributes and renders header/content slots in 12-column grid', async () => {
    const initial: DashboardLayoutItem[] = [
      { chartId: 1, x: 0, y: 0, w: 6, h: 4 },
      { chartId: 2, x: 6, y: 0, w: 6, h: 4 },
    ]
    const w = mount(DashboardGrid, {
      props: { modelValue: initial, editable: false },
      slots: {
        header: ({ item }) => h('span', { 'data-testid': `title-${item.chartId}` }, `图表 #${item.chartId}`),
        content: ({ item }) => h('div', { 'data-testid': `content-${item.chartId}` }, `内容 #${item.chartId}`),
      },
      attachTo: document.body,
    })
    await flushPromises()

    const gridEl = getGridEl(w.element)
    expect(gridEl.gridstack?.getColumn()).toBe(12)
    expect(gridEl.classList.contains('gs-12')).toBe(true)
    expect(w.emitted('update:modelValue')).toBeUndefined()

    const item1 = getItemEl(w.element, 1)
    const item2 = getItemEl(w.element, 2)
    expect(readDataCoords(item1)).toEqual(initial[0])
    expect(readDataCoords(item2)).toEqual(initial[1])
    expect(item1.querySelector('[data-testid="title-1"]')?.textContent).toBe('图表 #1')
    expect(item2.querySelector('[data-testid="content-2"]')?.textContent).toBe('内容 #2')
    w.unmount()
  })

  it('switches staticGrid cleanly between view and edit modes without remounting card children', async () => {
    const mountSpy = vi.fn()
    const unmountSpy = vi.fn()

    const w = mount(DashboardGrid, {
      props: {
        modelValue: [{ chartId: 10, x: 0, y: 0, w: 6, h: 4 }],
        editable: false,
      },
      slots: {
        header: ({ item, editable, remove }) =>
          h('div', [
            h('span', `Chart ${item.chartId}`),
            h('button', { 'data-testid': 'remove-btn', disabled: !editable, onClick: remove }, '移除'),
          ]),
        content: ({ item }) =>
          h(LifecycleProbe, { chartId: item.chartId, onMount: mountSpy, onUnmount: unmountSpy }),
      },
      attachTo: document.body,
    })
    await flushPromises()

    const gridEl = getGridEl(w.element)
    expect(gridEl.classList.contains('grid-stack-static')).toBe(true)
    expect(gridEl.classList.contains('gs-12')).toBe(true)
    expect(gridEl.getAttribute('gs-static')).toBe('true')
    expect(gridEl.querySelectorAll('.ui-resizable-handle')).toHaveLength(0)
    expect(mountSpy).toHaveBeenCalledTimes(1)

    // Calling removeChart directly in view mode is a no-op.
    w.vm.removeChart(10)
    await flushPromises()
    expect(w.emitted('remove')).toBeUndefined()
    expect(w.emitted('update:modelValue')).toBeUndefined()

    // Switch to edit mode.
    await w.setProps({ editable: true })
    await flushPromises()
    expect(gridEl.classList.contains('grid-stack-static')).toBe(false)
    expect(gridEl.classList.contains('gs-12')).toBe(true)
    expect(gridEl.getAttribute('gs-static')).toBeNull()
    expect(gridEl.querySelectorAll('.ui-resizable-handle').length).toBeGreaterThan(0)
    expect(mountSpy).toHaveBeenCalledTimes(1)
    expect(unmountSpy).toHaveBeenCalledTimes(0)

    // Switch back to view mode: GridStack's `grid-stack-static` & `gs-12` classes must stay intact.
    await w.setProps({ editable: false })
    await flushPromises()
    expect(gridEl.classList.contains('grid-stack-static')).toBe(true)
    expect(gridEl.classList.contains('gs-12')).toBe(true)
    expect(gridEl.getAttribute('gs-static')).toBe('true')
    expect(gridEl.querySelectorAll('.ui-resizable-handle')).toHaveLength(0)
    expect(mountSpy).toHaveBeenCalledTimes(1)
    expect(unmountSpy).toHaveBeenCalledTimes(0)

    w.unmount()
    expect(unmountSpy).toHaveBeenCalledTimes(1)
    expect(gridEl.gridstack).toBeUndefined()
  })

  it('emits updated layout and refreshes data-* attrs on drag/resize while enforcing bounds & anti-overlap', async () => {
    let currentLayout: DashboardLayoutItem[] = [
      { chartId: 1, x: 0, y: 0, w: 6, h: 4 },
      { chartId: 2, x: 6, y: 0, w: 6, h: 4 },
    ]
    const w = mount(DashboardGrid, {
      props: {
        modelValue: currentLayout,
        editable: true,
        'onUpdate:modelValue': (next: DashboardLayoutItem[]) => {
          currentLayout = next
          void w.setProps({ modelValue: next })
        },
      },
      attachTo: document.body,
    })
    await flushPromises()

    const gridEl = getGridEl(w.element)
    const gs = gridEl.gridstack!
    const item1 = getItemEl(w.element, 1)

    // Resize card 1 from w=6 to w=8, h=5 -> collides with card 2 at (6,0), pushing card 2 down!
    gs.update(item1, { w: 8, h: 5 })
    await nextTick()
    await flushPromises()

    expect(currentLayout[0]).toEqual({ chartId: 1, x: 0, y: 0, w: 8, h: 5 })
    expect(currentLayout[1].x).toBe(6)
    expect(currentLayout[1].y).toBe(5)
    expect(readDataCoords(item1)).toEqual({ chartId: 1, x: 0, y: 0, w: 8, h: 5 })
    expect(readDataCoords(getItemEl(w.element, 2))).toEqual({ chartId: 2, x: 6, y: 5, w: 6, h: 4 })

    // Try shrinking below min 2x2 -> GridStack enforces minW=2, minH=2.
    gs.update(item1, { w: 1, h: 1 })
    await nextTick()
    await flushPromises()
    expect(currentLayout[0]).toEqual({ chartId: 1, x: 0, y: 0, w: 2, h: 2 })
    expect(readDataCoords(item1)).toEqual({ chartId: 1, x: 0, y: 0, w: 2, h: 2 })

    // Try moving past y > 1000 -> clamped to 1000.
    gs.update(item1, { x: 2, y: 1200, w: 4, h: 3 })
    await nextTick()
    await flushPromises()
    expect(currentLayout[0]).toEqual({ chartId: 1, x: 2, y: 1000, w: 4, h: 3 })
    expect(readDataCoords(item1)).toEqual({ chartId: 1, x: 2, y: 1000, w: 4, h: 3 })

    w.unmount()
  })

  it('keeps crossFilter when a card is moved, pushed away or another one is removed (US-64)', async () => {
    const crossFilter = { fields: [{ fieldId: 101 }], excludedChartIds: [2], stale: true }
    const w = mount(DashboardGrid, {
      props: {
        modelValue: [
          { chartId: 1, x: 0, y: 0, w: 6, h: 4, crossFilter },
          { chartId: 2, x: 6, y: 0, w: 6, h: 4 },
          { chartId: 3, x: 0, y: 4, w: 6, h: 4, crossFilter: { fields: [{ fieldId: 102 }], excludedChartIds: [] } },
        ],
        editable: true,
      },
      attachTo: document.body,
    })
    await flushPromises()

    getGridEl(w.element).gridstack!.update(getItemEl(w.element, 1), { h: 5 })
    await nextTick()
    await flushPromises()
    const [moved] = w.emitted<[DashboardLayoutItem[]]>('update:modelValue')!.at(-1)!
    expect(moved[0]).toMatchObject({ h: 5, crossFilter })
    expect(moved[1].crossFilter).toBeUndefined()
    expect(moved[2]).toMatchObject({ y: 5, crossFilter: { fields: [{ fieldId: 102 }] } })

    w.vm.removeChart(2)
    const [remaining] = w.emitted<[DashboardLayoutItem[]]>('update:modelValue')!.at(-1)!
    expect(remaining.map((i) => i.crossFilter?.fields[0].fieldId)).toEqual([101, 102])
    w.unmount()
  })

  it('removes a card in edit mode via slot remove() and cleanly unmounts its teleported subtree', async () => {
    const unmountedIds: number[] = []
    let currentLayout: DashboardLayoutItem[] = [
      { chartId: 1, x: 0, y: 0, w: 6, h: 4 },
      { chartId: 2, x: 6, y: 0, w: 6, h: 4 },
    ]
    const removedEvents: number[] = []

    const w = mount(DashboardGrid, {
      props: {
        modelValue: currentLayout,
        editable: true,
        'onUpdate:modelValue': (next: DashboardLayoutItem[]) => {
          currentLayout = next
          void w.setProps({ modelValue: next })
        },
        onRemove: (id: number) => removedEvents.push(id),
      },
      slots: {
        header: ({ item, remove }) =>
          h('button', { 'data-testid': `remove-${item.chartId}`, onClick: remove }, '移除'),
        content: ({ item }) =>
          h(LifecycleProbe, {
            chartId: item.chartId,
            onUnmount: (id: number) => unmountedIds.push(id),
          }),
      },
      attachTo: document.body,
    })
    await flushPromises()

    const btn = (w.element as HTMLElement).querySelector<HTMLButtonElement>('[data-testid="remove-1"]')
    expect(btn).not.toBeNull()
    btn!.click()
    await nextTick()
    await flushPromises()

    expect(removedEvents).toEqual([1])
    expect(currentLayout).toEqual([{ chartId: 2, x: 6, y: 0, w: 6, h: 4 }])
    expect(unmountedIds).toEqual([1])
    expect(w.element.querySelector('[data-chart-id="1"]')).toBeNull()
    expect(w.element.querySelector('[data-chart-id="2"]')).not.toBeNull()

    w.unmount()
    expect(unmountedIds).toEqual([1, 2])
  })

  it('handles external layout reset / swapped positions without collision drift or remounting', async () => {
    const mountSpy = vi.fn()
    const updateSpy = vi.fn()
    const w = mount(DashboardGrid, {
      props: {
        modelValue: [
          { chartId: 1, x: 0, y: 0, w: 6, h: 4 },
          { chartId: 2, x: 6, y: 0, w: 6, h: 4 },
        ],
        editable: true,
        'onUpdate:modelValue': updateSpy,
      },
      slots: {
        content: ({ item }) => h(LifecycleProbe, { chartId: item.chartId, onMount: mountSpy }),
      },
      attachTo: document.body,
    })
    await flushPromises()
    expect(mountSpy).toHaveBeenCalledTimes(2)

    // External swap (e.g. Cancel Edit / 409 Conflict Reload).
    await w.setProps({
      modelValue: [
        { chartId: 1, x: 6, y: 0, w: 6, h: 4 },
        { chartId: 2, x: 0, y: 0, w: 6, h: 4 },
      ],
    })
    await flushPromises()

    expect(readDataCoords(getItemEl(w.element, 1))).toEqual({ chartId: 1, x: 6, y: 0, w: 6, h: 4 })
    expect(readDataCoords(getItemEl(w.element, 2))).toEqual({ chartId: 2, x: 0, y: 0, w: 6, h: 4 })
    expect(w.vm.getLayout()).toEqual([
      { chartId: 1, x: 6, y: 0, w: 6, h: 4 },
      { chartId: 2, x: 0, y: 0, w: 6, h: 4 },
    ])
    // Programmatic sync must not emit update:modelValue or remount cards.
    expect(updateSpy).not.toHaveBeenCalled()
    expect(mountSpy).toHaveBeenCalledTimes(2)
    w.unmount()
  })

  it('hosts EChart.vue cleanly, preserves instance across resize, and triggers ResizeObserver redraw', async () => {
    const nextFrame = () => new Promise((resolve) => requestAnimationFrame(resolve))
    const w = mount(DashboardGrid, {
      props: {
        modelValue: [{ chartId: 42, x: 0, y: 0, w: 6, h: 4 }],
        editable: true,
        'onUpdate:modelValue': (next: DashboardLayoutItem[]) => {
          void w.setProps({ modelValue: next })
        },
      },
      slots: {
        header: ({ item }) => h('span', `Sales #${item.chartId}`),
        content: () => h(EChart, { option: { series: [] } }),
      },
      attachTo: document.body,
    })
    await flushPromises()

    expect(charts).toHaveLength(1)
    const chart = charts[0]
    const echartObserver = observers.find((o) => o.target === chart.el)
    expect(echartObserver).toBeDefined()

    // Resize the grid item via GridStack -> ECharts instance must stay alive (not disposed/recreated).
    const gridEl = getGridEl(w.element)
    gridEl.gridstack!.update(getItemEl(w.element, 42), { w: 10, h: 6 })
    await nextTick()
    await flushPromises()
    expect(charts).toHaveLength(1)
    expect(chart.dispose).not.toHaveBeenCalled()

    // Simulate ResizeObserver firing after the grid item's box changed -> EChart resizes once per frame.
    echartObserver!.callback([], {} as ResizeObserver)
    echartObserver!.callback([], {} as ResizeObserver)
    await nextFrame()
    expect(chart.resize).toHaveBeenCalledTimes(1)

    // Remove card -> EChart disposes and disconnects ResizeObserver cleanly.
    await w.setProps({ modelValue: [] })
    await flushPromises()
    expect(chart.dispose).toHaveBeenCalledTimes(1)
    expect(echartObserver!.disconnect).toHaveBeenCalledTimes(1)

    w.unmount()
  })
})

<script setup lang="ts">
// One ECharts instance. Emits `rendered` after the first `finished` event that follows each
// setOption, i.e. once the new option is drawn, animation included (US-47). Follows the size of
// its element (window resize, dashboard grid resize). With `interaction` (US-64) it also emits
// `point-click` for the clickable marks, and shows the hand cursor on those only.
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { ECElementEvent, EChartsOption } from 'echarts'
import type { ChartPoint } from '../../charts/index'
import { init, type EChartsType } from './echarts'
import type { ChartInteraction } from './interaction'

const props = defineProps<{ option: EChartsOption; interaction?: ChartInteraction | null }>()
const emit = defineEmits<{ rendered: []; 'point-click': [point: ChartPoint] }>()

const el = ref<HTMLDivElement>()
let chart: EChartsType | undefined
/** setOption was called and its `finished` has not come yet. */
let pending = false
let observer: ResizeObserver | undefined
let frame = 0

function draw(): void {
  if (!chart) return
  pending = true
  const series = props.interaction?.series
  chart.setOption(series ? { ...props.option, series } : props.option, { notMerge: true })
}

/** The clickable mark under a mouse event, if any. */
function clickablePoint(event: ECElementEvent): ChartPoint | null {
  if (!chart || !props.interaction || event.componentType !== 'series' || event.seriesIndex === undefined) return null
  const { seriesIndex } = event
  let dataIndex: number | undefined = event.dataIndex
  if (dataIndex === undefined) {
    // On a line or an area between its points: the nearest category of the X axis.
    const mouse = event.event
    const at = mouse && chart.convertFromPixel({ seriesIndex }, [mouse.offsetX, mouse.offsetY])
    if (!Array.isArray(at)) return null
    dataIndex = at[0]
  }
  const point: ChartPoint = { kind: 'mark', seriesIndex, dataIndex }
  return props.interaction.isClickable(point) ? point : null
}

function onClick(event: ECElementEvent): void {
  const point = clickablePoint(event)
  if (point) emit('point-click', point)
}

/** ECharts shows a hand on every mark; take it back where a click would do nothing. */
function onMouseMove(event: ECElementEvent): void {
  if (props.interaction && event.componentType === 'series' && !clickablePoint(event)) {
    chart?.getZr().setCursorStyle('default')
  }
}

function onFinished(): void {
  if (!pending) return
  pending = false
  emit('rendered')
}

/** Resize at most once per frame, however many size changes come in. */
function scheduleResize(): void {
  if (frame) return
  frame = requestAnimationFrame(() => {
    frame = 0
    chart?.resize()
  })
}

onMounted(() => {
  if (!el.value) return
  chart = init(el.value)
  chart.on('finished', onFinished)
  chart.on('click', onClick)
  chart.on('mousemove', onMouseMove)
  draw()
  if (typeof ResizeObserver === 'function') {
    observer = new ResizeObserver(scheduleResize)
    observer.observe(el.value)
  } else {
    window.addEventListener('resize', scheduleResize)
  }
})

watch(
  () => [props.option, props.interaction] as const,
  ([option, interaction], [oldOption, oldInteraction]) => {
    if (option === oldOption && interaction?.series && oldInteraction?.series) {
      // Only the selection changed: merge, which keeps what the user hid in the legend.
      chart?.setOption({ series: interaction.series })
    } else {
      draw()
    }
  },
)

onBeforeUnmount(() => {
  observer?.disconnect()
  window.removeEventListener('resize', scheduleResize)
  if (frame) cancelAnimationFrame(frame)
  chart?.dispose()
  chart = undefined
})
</script>

<template>
  <div
    ref="el"
    class="echart"
    data-testid="echart"
  />
</template>

<style scoped>
.echart {
  width: 100%;
  height: 100%;
  min-height: 0;
}
</style>

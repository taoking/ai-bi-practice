<script setup lang="ts">
// One ECharts instance. Emits `rendered` after the first `finished` event that follows each
// setOption, i.e. once the new option is drawn, animation included (US-47). Follows the size of
// its element (window resize, dashboard grid resize).
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { EChartsOption } from 'echarts'
import { init, type EChartsType } from './echarts'

const props = defineProps<{ option: EChartsOption }>()
const emit = defineEmits<{ rendered: [] }>()

const el = ref<HTMLDivElement>()
let chart: EChartsType | undefined
/** setOption was called and its `finished` has not come yet. */
let pending = false
let observer: ResizeObserver | undefined
let frame = 0

function draw(): void {
  if (!chart) return
  pending = true
  chart.setOption(props.option, { notMerge: true })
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
  draw()
  if (typeof ResizeObserver === 'function') {
    observer = new ResizeObserver(scheduleResize)
    observer.observe(el.value)
  } else {
    window.addEventListener('resize', scheduleResize)
  }
})

watch(() => props.option, draw)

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

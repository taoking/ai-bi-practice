<script setup lang="ts">
// Draws the parent lines over the designer grid (#592). The boxes are those of the rendered cells: heights and
// merged cells are up to the browser. Scrolls with the table and lets the mouse through.
import { onBeforeUnmount, onMounted, shallowRef, watch } from 'vue'
import type { ReportTemplate } from '../api/types'
import { cellLabel } from './gridModel'
import { edgePath, type Box, type ParentEdge } from './parentLines'

const props = defineProps<{
  table: HTMLElement | null
  /** Whatever changes the layout comes with a new template. */
  template: ReportTemplate
  edges: readonly ParentEdge[]
}>()

interface Line {
  key: string
  axis: ParentEdge['axis']
  from: string
  to: string
  path: string
}

const lines = shallowRef<Line[]>([])
const size = shallowRef({ width: 0, height: 0 })

function measure(): void {
  const { table, edges } = props
  if (!table || edges.length === 0) {
    lines.value = []
    return
  }
  const origin = table.getBoundingClientRect()
  const wanted = new Set(edges.flatMap(({ parent, child }) => [parent.id, child.id]))
  const boxes = new Map<string, Box>()
  for (const td of table.querySelectorAll<HTMLElement>('td[data-cell-id]')) {
    const id = td.dataset.cellId!
    if (!wanted.has(id)) continue
    const rect = td.getBoundingClientRect()
    boxes.set(id, {
      left: rect.left - origin.left,
      top: rect.top - origin.top,
      right: rect.right - origin.left,
      bottom: rect.bottom - origin.top,
    })
  }
  size.value = { width: origin.width, height: origin.height }
  lines.value = edges.flatMap(({ axis, parent, child }) => {
    const from = boxes.get(parent.id)
    const to = boxes.get(child.id)
    if (!from || !to) return []
    return {
      key: `${axis}:${parent.id}:${child.id}`,
      axis,
      from: cellLabel(parent.row, parent.column),
      to: cellLabel(child.row, child.column),
      path: edgePath(axis, from, to),
    }
  })
}

watch(() => [props.table, props.template, props.edges], measure, { flush: 'post' })

let observer: ResizeObserver | null = null
function observe(table: HTMLElement | null): void {
  observer?.disconnect()
  if (table) observer?.observe(table)
}
onMounted(() => {
  if (typeof ResizeObserver !== 'undefined') observer = new ResizeObserver(measure)
  observe(props.table)
  measure()
})
watch(() => props.table, observe, { flush: 'post' })
onBeforeUnmount(() => observer?.disconnect())
</script>

<template>
  <svg
    v-if="lines.length > 0"
    class="parent-lines"
    :width="size.width"
    :height="size.height"
    aria-hidden="true"
    data-test="parent-lines"
  >
    <defs>
      <marker
        v-for="axis in (['left', 'up'] as const)"
        :id="`parent-line-tip-${axis}`"
        :key="axis"
        viewBox="0 0 6 6"
        refX="5"
        refY="3"
        markerWidth="6"
        markerHeight="6"
        markerUnits="userSpaceOnUse"
        orient="auto"
      >
        <path
          d="M0 0L6 3L0 6z"
          :class="`parent-lines__tip--${axis}`"
        />
      </marker>
      <marker
        v-for="axis in (['left', 'up'] as const)"
        :id="`parent-line-start-${axis}`"
        :key="`start-${axis}`"
        viewBox="0 0 6 6"
        refX="3"
        refY="3"
        markerWidth="6"
        markerHeight="6"
        markerUnits="userSpaceOnUse"
      >
        <circle
          cx="3"
          cy="3"
          r="2.5"
          :class="`parent-lines__tip--${axis}`"
        />
      </marker>
    </defs>
    <path
      v-for="line in lines"
      :key="line.key"
      :d="line.path"
      class="parent-lines__line"
      :class="`parent-lines__line--${line.axis}`"
      :marker-start="`url(#parent-line-start-${line.axis})`"
      :marker-end="`url(#parent-line-tip-${line.axis})`"
      :data-axis="line.axis"
      :data-from="line.from"
      :data-to="line.to"
      data-test="parent-line"
    />
  </svg>
</template>

<style scoped>
/* Over the cells, under the sticky headers. */
.parent-lines {
  position: absolute;
  top: 0;
  left: 0;
  z-index: 0;
  pointer-events: none;
}

.parent-lines__line {
  fill: none;
  stroke-width: 1.5;
}

.parent-lines__line--left {
  stroke: var(--el-color-primary);
}

.parent-lines__line--up {
  stroke: var(--el-color-success);
}

.parent-lines__tip--left {
  fill: var(--el-color-primary);
}

.parent-lines__tip--up {
  fill: var(--el-color-success);
}
</style>

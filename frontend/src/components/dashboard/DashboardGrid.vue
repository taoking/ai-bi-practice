<script setup lang="ts">
// 12-column dashboard grid layout component (PRD US-61, DB-02; ADR-001: gridstack 14.1.1).
// Thin wrapper over GridStack.init() + Vue <Teleport>:
// - GridStack owns `.grid-stack` and `.grid-stack-item` DOM nodes (never wrapped in Vue ref()
//   to avoid deep proxy corruption of GridStack internals).
// - Vue owns card content via <Teleport> into `.grid-stack-item-content`, preserving Pinia/Router
//   context, scoped slots (`#header` / `#content`), and live ECharts instances across drag/resize.
// - Never overrides GridStack.renderCB or uses innerHTML / v-html (PRD §2.10).
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { GridStack, type GridItemHTMLElement, type GridStackNode } from 'gridstack'
import 'gridstack/dist/gridstack.min.css'
import type { DashboardLayoutItem } from '../../api/types'
import {
  areLayoutsEqual,
  clampLayoutItem,
  DEFAULT_CELL_HEIGHT,
  DEFAULT_GRID_MARGIN,
  GRID_COLUMNS,
  GRID_MAX_H,
  GRID_MAX_W,
  GRID_MIN_H,
  GRID_MIN_W,
  normalizeLayout,
  removeChartFromLayout,
} from './layout'

const props = withDefaults(
  defineProps<{
    /** Layout items (`DashboardLayoutItem[]` from openapi.yaml). */
    modelValue: DashboardLayoutItem[]
    /** Edit mode (drag, resize, remove enabled) vs view mode (`staticGrid: true`, locked). */
    editable?: boolean
    /** Single row height in px. Explicit px gives cards definite height and avoids ResizeObserver on init. */
    cellHeight?: number
    /** Margin around each card in px. */
    margin?: number
    /** Minimum visible rows in the grid container. */
    minRow?: number
    /** GridStack placement gravity: `'float'` keeps exact saved coordinates; `'top'` packs upward. */
    mode?: 'float' | 'top'
  }>(),
  {
    editable: false,
    cellHeight: DEFAULT_CELL_HEIGHT,
    margin: DEFAULT_GRID_MARGIN,
    minRow: 0,
    mode: 'float',
  },
)

const emit = defineEmits<{
  'update:modelValue': [layout: DashboardLayoutItem[]]
  remove: [chartId: number]
}>()

defineSlots<{
  header?: (props: { item: DashboardLayoutItem; editable: boolean; remove: () => void }) => unknown
  content?: (props: { item: DashboardLayoutItem; editable: boolean }) => unknown
  empty?: (props: { editable: boolean }) => unknown
}>()

const gridEl = ref<HTMLDivElement | null>(null)
// Plain non-reactive reference: Vue reactive proxies break GridStack internals.
let grid: GridStack | null = null
const itemEls = new Map<number, GridItemHTMLElement>()
// Shallow ref holding Teleport targets; replaced on add/remove without deeply proxying DOM nodes.
const contentTargets = shallowRef<Map<number, HTMLElement>>(new Map())
let syncingFromProps = false

const normalizedItems = computed<DashboardLayoutItem[]>(() => normalizeLayout(props.modelValue))

function stampItemAttrs(el: HTMLElement, item: DashboardLayoutItem): void {
  el.setAttribute('data-testid', 'dashboard-grid-item')
  el.setAttribute('data-chart-id', String(item.chartId))
  el.setAttribute('data-x', String(item.x))
  el.setAttribute('data-y', String(item.y))
  el.setAttribute('data-w', String(item.w))
  el.setAttribute('data-h', String(item.h))
}

/** `item` at the position GridStack has it; GridStack knows nothing but the position. */
function readNodeItem(node: GridStackNode | undefined, item: DashboardLayoutItem): DashboardLayoutItem {
  if (
    !node ||
    node.x === undefined ||
    node.y === undefined ||
    node.w === undefined ||
    node.h === undefined
  ) {
    return clampLayoutItem(item)
  }
  return clampLayoutItem({
    ...item,
    x: node.x,
    y: node.y,
    w: node.w,
    h: node.h,
  })
}

function createItemElement(item: DashboardLayoutItem): {
  itemEl: GridItemHTMLElement
  contentEl: HTMLDivElement
} {
  const itemEl = document.createElement('div') as GridItemHTMLElement
  itemEl.className = 'grid-stack-item'
  stampItemAttrs(itemEl, item)

  const contentEl = document.createElement('div')
  contentEl.className = 'grid-stack-item-content dashboard-grid__item-content'
  itemEl.appendChild(contentEl)

  return { itemEl, contentEl }
}

function refreshDomAttributesFromGrid(items: readonly DashboardLayoutItem[]): void {
  for (const item of items) {
    const el = itemEls.get(item.chartId)
    if (!el) continue
    const actual = readNodeItem(el.gridstackNode, item)
    stampItemAttrs(el, actual)
  }
}

function toWidgetOpts(item: DashboardLayoutItem) {
  return {
    id: String(item.chartId),
    x: item.x,
    y: item.y,
    w: item.w,
    h: item.h,
    minW: GRID_MIN_W,
    maxW: GRID_MAX_W,
    minH: GRID_MIN_H,
    maxH: GRID_MAX_H,
  }
}

function syncLayoutToGrid(items: readonly DashboardLayoutItem[]): void {
  if (!grid || !gridEl.value) return

  const desiredIds = new Set(items.map((item) => item.chartId))
  const toRemove: number[] = []
  for (const id of itemEls.keys()) {
    if (!desiredIds.has(id)) toRemove.push(id)
  }

  let hasAdditions = false
  let hasExistingUpdates = false
  for (const item of items) {
    const existing = itemEls.get(item.chartId)
    if (!existing) {
      hasAdditions = true
    } else {
      const node = existing.gridstackNode
      if (!node || node.x !== item.x || node.y !== item.y || node.w !== item.w || node.h !== item.h) {
        hasExistingUpdates = true
      }
    }
  }

  if (toRemove.length === 0 && !hasAdditions && !hasExistingUpdates) {
    refreshDomAttributesFromGrid(items)
    return
  }

  syncingFromProps = true
  let targetsChanged = false
  const nextTargets = new Map(contentTargets.value)
  try {
    grid.batchUpdate(true)

    for (const chartId of toRemove) {
      const el = itemEls.get(chartId)
      itemEls.delete(chartId)
      if (nextTargets.delete(chartId)) {
        targetsChanged = true
      }
      if (el) {
        grid.removeWidget(el, true, false)
      }
    }

    for (const item of items) {
      if (!itemEls.has(item.chartId)) {
        const { itemEl, contentEl } = createItemElement(item)
        gridEl.value.appendChild(itemEl)
        grid.makeWidget(itemEl, toWidgetOpts(item))
        itemEls.set(item.chartId, itemEl)
        nextTargets.set(item.chartId, contentEl)
        targetsChanged = true
      }
    }

    grid.batchUpdate(false)

    // Use `load(..., false)` when existing items were repositioned externally (e.g. reset /
    // 409 reload / swapped coordinates) so GridStack repositions all nodes cleanly without
    // intermediate swap collisions and without touching DOM ownership.
    if (hasExistingUpdates) {
      grid.load(items.map(toWidgetOpts), false)
    }

    refreshDomAttributesFromGrid(items)
  } finally {
    syncingFromProps = false
  }

  if (targetsChanged) {
    contentTargets.value = nextTargets
  }
}

function getLayout(): DashboardLayoutItem[] {
  return normalizedItems.value.map((item) => {
    const el = itemEls.get(item.chartId)
    return readNodeItem(el?.gridstackNode, item)
  })
}

function handleGridChange(): void {
  if (syncingFromProps || !grid || grid.isIgnoreChangeCB()) return

  const clampedFixes: Array<{ el: GridItemHTMLElement; item: DashboardLayoutItem }> = []
  const nextLayout = normalizedItems.value.map((item) => {
    const el = itemEls.get(item.chartId)
    const node = el?.gridstackNode
    const actual = readNodeItem(node, item)
    if (el) {
      stampItemAttrs(el, actual)
      if (
        node &&
        (node.x !== actual.x || node.y !== actual.y || node.w !== actual.w || node.h !== actual.h)
      ) {
        clampedFixes.push({ el, item: actual })
      }
    }
    return actual
  })

  if (clampedFixes.length > 0) {
    syncingFromProps = true
    try {
      for (const fix of clampedFixes) {
        grid.update(fix.el, {
          x: fix.item.x,
          y: fix.item.y,
          w: fix.item.w,
          h: fix.item.h,
        })
        stampItemAttrs(fix.el, fix.item)
      }
    } finally {
      syncingFromProps = false
    }
  }

  if (!areLayoutsEqual(normalizedItems.value, nextLayout)) {
    emit('update:modelValue', nextLayout)
  }
}

function removeChart(chartId: number): void {
  if (!props.editable) return
  const current = getLayout()
  const next = removeChartFromLayout(current, chartId)
  if (next.length === current.length) return
  emit('update:modelValue', next)
  emit('remove', chartId)
}

onMounted(() => {
  if (!gridEl.value) return
  grid = GridStack.init(
    {
      column: GRID_COLUMNS,
      cellHeight: props.cellHeight,
      margin: props.margin,
      minRow: props.minRow,
      mode: props.mode,
      staticGrid: !props.editable,
      auto: false,
      animate: true,
      alwaysShowResizeHandle: true,
      resizable: {
        handles: 'se, e, s',
      },
      draggable: {
        handle: '.grid-stack-item-content',
        cancel: 'input,textarea,button,select,option,a,[data-no-drag]',
      },
    },
    gridEl.value,
  )
  if (!grid) return
  grid.on('change', handleGridChange)
  syncLayoutToGrid(normalizedItems.value)
})

watch(
  normalizedItems,
  (next) => {
    syncLayoutToGrid(next)
  },
)

watch(
  () => props.editable,
  (isEditable) => {
    grid?.setStatic(!isEditable)
  },
)

watch(
  () => props.cellHeight,
  (nextHeight) => {
    grid?.cellHeight(nextHeight)
  },
)

watch(
  () => props.margin,
  (nextMargin) => {
    grid?.margin(nextMargin)
  },
)

watch(
  () => props.mode,
  (nextMode) => {
    grid?.mode(nextMode)
  },
)

onBeforeUnmount(() => {
  if (grid) {
    grid.offAll()
    grid.destroy(false)
    grid = null
  }
  itemEls.clear()
  contentTargets.value = new Map()
})

defineExpose({
  getLayout,
  removeChart,
})
</script>

<template>
  <div
    class="dashboard-grid-host"
    :class="{
      'dashboard-grid-host--editing': editable,
      'dashboard-grid-host--empty': normalizedItems.length === 0,
    }"
  >
    <div
      v-if="normalizedItems.length === 0"
      class="dashboard-grid__empty"
      data-testid="dashboard-grid-empty"
    >
      <slot
        name="empty"
        :editable="editable"
      >
        暂无图表
      </slot>
    </div>

    <!-- Keep class static on gridEl: GridStack mutates classList imperatively (gs-12, grid-stack-static, grid-stack-animate), and a dynamic :class binding would overwrite them on re-render. -->
    <div
      ref="gridEl"
      class="grid-stack dashboard-grid"
      :data-editable="String(editable)"
      data-testid="dashboard-grid"
    />

    <template
      v-for="item in normalizedItems"
      :key="item.chartId"
    >
      <Teleport
        v-if="contentTargets.get(item.chartId)"
        :to="contentTargets.get(item.chartId)!"
      >
        <div
          class="dashboard-grid__card"
          data-testid="dashboard-grid-card"
        >
          <div
            v-if="$slots.header"
            class="dashboard-grid__header"
            data-testid="dashboard-grid-header"
          >
            <slot
              name="header"
              :item="item"
              :editable="editable"
              :remove="() => removeChart(item.chartId)"
            />
          </div>
          <div
            class="dashboard-grid__body"
            data-testid="dashboard-grid-body"
          >
            <slot
              name="content"
              :item="item"
              :editable="editable"
            />
          </div>
        </div>
      </Teleport>
    </template>
  </div>
</template>

<style scoped>
.dashboard-grid-host {
  position: relative;
  width: 100%;
  min-width: 0;
}

.dashboard-grid {
  width: 100%;
}

.dashboard-grid-host--empty .dashboard-grid {
  min-height: 0;
}

.dashboard-grid__empty {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 240px;
  padding: 24px;
  color: var(--el-text-color-secondary);
  border: 1px dashed var(--el-border-color);
  border-radius: 6px;
}

.dashboard-grid-host :deep(.dashboard-grid__item-content) {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.dashboard-grid__card {
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
  min-height: 0;
  overflow: hidden;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-light);
  border-radius: 6px;
  box-sizing: border-box;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.dashboard-grid-host--editing .dashboard-grid__card:hover {
  border-color: var(--el-color-primary-light-3);
  box-shadow: 0 2px 8px rgb(0 0 0 / 6%);
}

.dashboard-grid__header {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-height: 40px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
  box-sizing: border-box;
}

.dashboard-grid-host--editing .dashboard-grid__header {
  cursor: grab;
  user-select: none;
}

.dashboard-grid-host--editing :deep(.ui-draggable-dragging) .dashboard-grid__header {
  cursor: grabbing;
}

.dashboard-grid__body {
  position: relative;
  display: flex;
  flex: 1 1 0;
  flex-direction: column;
  width: 100%;
  min-height: 0;
  overflow: hidden;
}

.dashboard-grid__body :deep(.chart-container) {
  min-height: 0;
}
</style>

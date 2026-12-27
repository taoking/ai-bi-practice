<script setup lang="ts">
// Prints a report through the browser (PRD US-97, 架构 §3.8.1). The button, Ctrl+P and saving as PDF all go through
// `prepare`, from the `beforeprint` event at the latest: it puts the contents next to `#app`, which is hidden on paper,
// adds the `@page` rule and fits the table to the page. `afterprint` takes all of it away again.
//
// `beforeprint` is the last chance before the page is laid out, and comes in the middle of `window.print()`, so
// everything here is done at once: the contents are mounted with `render`, not by changing what a template shows.
import { h, onBeforeUnmount, onMounted, render, useTemplateRef, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import type { ReportResult } from '../../api/types'
import { resultColumnWidths } from '../tableGrid'
import { pageCss, pageOf } from './pageCss'
import { printScale, printWarnings } from './printLayout'
import ReportPrintContent from './ReportPrintContent.vue'

const props = defineProps<{
  title: string
  /** The one shown; `null` while there is none, or it is being replaced. */
  result: ReportResult | null
}>()

const MEASURING_CLASS = 'report-print--measuring'

/** Dialogs and menus are next to `#app` as well. Element Plus keeps `body` from scrolling while a dialog is open. */
const ONLY_SHEET_CSS = `@media print {
  html, body { width: auto !important; height: auto !important; margin: 0 !important; padding: 0 !important; overflow: visible !important; }
  body > :not(.report-print) { display: none !important; }
}`

const host = useTemplateRef<HTMLElement>('host')
let prepared: { style: HTMLStyleElement; warnings: string[] } | null = null
let disposed = false

function draw(element: HTMLElement, columnWidths: readonly number[] | null, scale: number): void {
  render(h(ReportPrintContent, { title: props.title, result: props.result, columnWidths, scale }), element)
}

/** Widths with nothing but the contents to decide. Rounded up: on paper, text can be a little wider. */
function measureColumns(element: HTMLElement): number[] {
  draw(element, null, 1)
  return Array.from(
    element.querySelectorAll('.report-print__measure td'),
    (td) => Math.ceil(td.getBoundingClientRect().width) + 1,
  )
}

/** Once for the same result. Returns what the user should know before it is printed. */
function prepare(): string[] {
  if (prepared) return prepared.warnings
  const element = host.value
  if (!element) return []
  const { result } = props
  const style = document.createElement('style')
  let warnings: string[] = []
  if (result) {
    const page = pageOf(result)
    element.classList.add(MEASURING_CLASS)
    const widths = resultColumnWidths(result) ?? measureColumns(element)
    const scale = printScale(widths.reduce((sum, width) => sum + width, 0), page)
    draw(element, widths, scale)
    warnings = printWarnings(scale, element.querySelector('thead')?.offsetHeight ?? 0, page)
    element.classList.remove(MEASURING_CLASS)
    style.textContent = `${pageCss(page)}\n${ONLY_SHEET_CSS}`
  } else {
    draw(element, null, 1)
    style.textContent = ONLY_SHEET_CSS
  }
  document.head.append(style)
  prepared = { style, warnings }
  return warnings
}

function clear(): void {
  if (!prepared) return
  prepared.style.remove()
  prepared = null
  if (host.value) render(null, host.value)
}

/** Asks first when it will be hard to read or the header is not repeated. Ctrl+P leaves no time to ask. */
async function print(): Promise<void> {
  const { result } = props
  if (!result) return
  const warnings = prepare()
  if (warnings.length > 0) {
    try {
      await ElMessageBox.confirm(warnings.join(''), '打印', {
        confirmButtonText: '仍然打印',
        cancelButtonText: '取消',
        type: 'warning',
      })
    } catch {
      clear()
      return
    }
    if (disposed || props.result !== result) return
  }
  window.print()
}

watch(() => [props.title, props.result], clear)

onMounted(() => {
  window.addEventListener('beforeprint', prepare)
  window.addEventListener('afterprint', clear)
})

onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('beforeprint', prepare)
  window.removeEventListener('afterprint', clear)
  clear()
})

defineExpose({ print })
</script>

<template>
  <Teleport to="body">
    <div
      ref="host"
      class="report-print"
      data-test="print-sheet"
    />
  </Teleport>
</template>

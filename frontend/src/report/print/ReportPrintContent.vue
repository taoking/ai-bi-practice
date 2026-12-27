<script setup lang="ts">
// What is printed of a report (PRD US-97, 架构 §3.8.1): name, fetch time, every notice as on the page, and the table.
// Rows before the repeated header are a table of their own, with the same columns.
import { computed, h, type FunctionalComponent } from 'vue'
import type { ReportResult } from '../../api/types'
import { formatDateTimeSeconds } from '../../utils/format'
import { gridLineCss, seamCss } from '../cellCss'
import { buildReportGrid, resultCellStyles, type RenderReportRow } from '../tableGrid'
import { pageOf } from './pageCss'
import { splitRows } from './printLayout'

const props = defineProps<{
  title: string
  /** `null`: there is nothing to print. */
  result: ReportResult | null
  /** `null`: the contents decide, all rows are in one table and `MEASURE_CLASS` marks a row with every column. */
  columnWidths: readonly number[] | null
  scale: number
}>()

const page = computed(() => props.result && pageOf(props.result))
const grid = computed(() => props.result ? buildReportGrid(props.result) : [])
const styles = computed(() => resultCellStyles(grid.value))
const rows = computed(() => splitRows(grid.value, page.value?.headerRows))
const seam = computed(() => seamCss(rows.value.above, rows.value.header[0], page.value?.gridLines ?? true))

const tableStyle = computed(() => ({
  '--report-print-line': gridLineCss(page.value?.gridLines ?? true),
  ...(props.columnWidths ? { width: `${props.columnWidths.reduce((sum, width) => sum + width, 0)}px` } : {}),
}))

const PrintRows: FunctionalComponent<{ rows: readonly RenderReportRow[] }> = ({ rows: list }) =>
  list.map((row) =>
    h(
      'tr',
      { key: row.row, 'data-row': row.row },
      row.cells.map((cell) =>
        h(
          'td',
          {
            key: cell.column,
            rowspan: cell.rowSpan > 1 ? cell.rowSpan : undefined,
            colspan: cell.columnSpan > 1 ? cell.columnSpan : undefined,
            class: `report-print__cell--${cell.align}`,
            style: [styles.value.get(cell), seam.value.get(cell)],
          },
          cell.text,
        ),
      ),
    ),
  )
PrintRows.props = ['rows']
</script>

<template>
  <p
    v-if="!result"
    data-test="print-nothing"
  >
    没有可以打印的结果
  </p>
  <template v-else>
    <h1
      class="report-print__title"
      data-test="print-title"
    >
      {{ title }}
    </h1>
    <p
      class="report-print__time"
      data-test="print-generated-at"
    >
      取数时间：{{ formatDateTimeSeconds(result.generatedAt) }}
    </p>
    <p
      v-for="(notice, i) in result.notices"
      :key="i"
      class="report-print__notice"
      data-test="print-notice"
    >
      {{ notice.message }}
    </p>
    <div
      class="report-print__tables"
      :style="{ '--report-print-scale': scale }"
    >
      <table
        v-if="columnWidths && rows.above.length > 0"
        key="above"
        class="report-print__table report-print__table--fixed"
        :style="tableStyle"
        data-test="print-table-above"
      >
        <colgroup>
          <col
            v-for="(width, i) in columnWidths"
            :key="i"
            :style="{ width: `${width}px` }"
          >
        </colgroup>
        <tbody>
          <print-rows :rows="rows.above" />
        </tbody>
      </table>
      <table
        key="main"
        class="report-print__table"
        :class="{ 'report-print__table--fixed': columnWidths }"
        :style="tableStyle"
        data-test="print-table"
      >
        <colgroup v-if="columnWidths">
          <col
            v-for="(width, i) in columnWidths"
            :key="i"
            :style="{ width: `${width}px` }"
          >
        </colgroup>
        <thead v-if="rows.header.length > 0">
          <print-rows :rows="rows.header" />
        </thead>
        <tbody>
          <print-rows :rows="rows.body" />
        </tbody>
        <tbody v-if="!columnWidths">
          <print-rows :rows="rows.above" />
          <tr class="report-print__measure">
            <td
              v-for="column in result.columnCount"
              :key="column"
            />
          </tr>
        </tbody>
      </table>
    </div>
  </template>
</template>

<style>
/* Not scoped: the rows are vnodes without the scope ID. */
.report-print {
  display: none;
  color: #000;
  font-size: 13px;
  line-height: 1.5;
  -webkit-print-color-adjust: exact;
  print-color-adjust: exact;
}

@media print {
  .report-print {
    display: block;
  }
}

/* Laid out, but neither seen nor making the page any longer. */
.report-print.report-print--measuring {
  display: block;
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 0;
  overflow: hidden;
  visibility: hidden;
}

.report-print__title {
  margin: 0 0 4px;
  font-size: 18px;
}

.report-print__time,
.report-print__notice {
  margin: 0 0 6px;
  overflow-wrap: anywhere;
}

.report-print__tables {
  zoom: var(--report-print-scale);
}

.report-print__table {
  width: max-content;
  border-collapse: collapse;
}

.report-print__table--fixed {
  table-layout: fixed;
}

.report-print__table thead {
  display: table-header-group;
}

.report-print__table tr {
  break-inside: auto;
}

.report-print__table td {
  min-width: 64px;
  max-width: 320px;
  height: 30px;
  padding: 4px 10px;
  box-sizing: border-box;
  border: var(--report-print-line);
  white-space: pre-wrap;
  word-break: break-word;
  vertical-align: middle;
}

.report-print__table--fixed td {
  min-width: 0;
  max-width: none;
}

/* Rows stay in one piece. Not cells of several rows: they would push the whole group to the next page. */
.report-print__table td:not([rowspan]) {
  break-inside: avoid;
}

.report-print__table td[rowspan] {
  vertical-align: top;
}

.report-print__table .report-print__cell--center {
  text-align: center;
}

.report-print__table .report-print__cell--right {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
</style>

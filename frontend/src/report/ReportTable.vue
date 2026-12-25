<script setup lang="ts">
// Shared plain-<table> renderer for report results (架构 §3.7, PRD US-97).
// Used by the report view page, designer preview, and (later) print layout.
// - Plain <table> with rowspan / colspan; covered slots emit no <td>.
// - Aligns by styles[].dataType, formats time-grain dates via formatTimeGrain, never rounds numbers.
// - Never uses v-html: every cell is rendered as plain text.
import { computed } from 'vue'
import type { ReportResult } from '../api/types'
import { buildReportGrid } from './tableGrid'

const props = defineProps<{
  result: ReportResult
}>()

const rows = computed(() => buildReportGrid(props.result))
</script>

<template>
  <div
    class="report-table"
    data-testid="report-table-wrap"
  >
    <table
      class="report-table__table"
      data-testid="report-table"
    >
      <tbody>
        <tr
          v-for="row in rows"
          :key="row.row"
          :data-row="row.row"
        >
          <td
            v-for="cell in row.cells"
            :key="cell.column"
            :rowspan="cell.rowSpan > 1 ? cell.rowSpan : undefined"
            :colspan="cell.columnSpan > 1 ? cell.columnSpan : undefined"
            :class="[
              'report-table__cell',
              `report-table__cell--${cell.align}`,
              {
                'report-table__cell--empty': cell.empty,
                'report-table__cell--merged-row': cell.rowSpan > 1,
              },
            ]"
            :data-row="cell.row"
            :data-col="cell.column"
            :data-align="cell.align"
          >
            {{ cell.text }}
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.report-table {
  width: 100%;
  overflow: auto;
  background: var(--el-bg-color);
}

.report-table__table {
  width: max-content;
  min-width: 100%;
  border-collapse: collapse;
  border-spacing: 0;
  font-size: 13px;
  line-height: 1.5;
  color: var(--el-text-color-primary);
}

.report-table__cell {
  min-width: 64px;
  height: 30px;
  padding: 4px 10px;
  box-sizing: border-box;
  border: 1px solid var(--el-border-color-light);
  white-space: pre-wrap;
  word-break: break-word;
  vertical-align: middle;
}

.report-table__cell--left {
  text-align: left;
}

.report-table__cell--right {
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.report-table__cell--merged-row {
  vertical-align: top;
}

.report-table__cell--empty {
  color: var(--el-text-color-placeholder);
}

@media print {
  .report-table {
    overflow: visible;
  }

  .report-table__table {
    width: 100%;
    font-size: 11px;
  }

  .report-table__cell {
    border-color: #999;
  }
}
</style>

<script setup lang="ts">
// Read-only table of a preview result: table preview (US-17), dataset preview (#145). Shows the rows
// in the order the backend returned them: previews have no default sort (#19) and no header sort.
// Headers show the column name and its type; UNKNOWN cells read "[不支持的类型]"; a truncated
// result gets the US-25 notice.
// Layout: the table fills its parent (`height="100%"`, scrolls inside), so the parent must have a
// definite height (e.g. a flex child with `min-height: 0`), or the table collapses.
import { computed } from 'vue'
import { ElTable, ElTableColumn } from 'element-plus'
import type { CellValue, QueryResult, ResultColumn } from '../../api/types'
import { DATA_TYPE_LABELS, formatCell, UNSUPPORTED_CELL } from '../../utils/format'
import TruncatedNotice from './TruncatedNotice.vue'

const props = defineProps<{
  result: QueryResult
}>()

/** el-table records keyed by column key. */
const records = computed(() =>
  props.result.rows.map((row) => Object.fromEntries(props.result.columns.map((c, i) => [c.key, row[i] ?? null]))),
)

function cell(value: CellValue, column: ResultColumn): string {
  return column.dataType === 'UNKNOWN' ? UNSUPPORTED_CELL : formatCell(value, column)
}

function muted(value: CellValue, column: ResultColumn): boolean {
  return value === null || column.dataType === 'UNKNOWN'
}
</script>

<template>
  <div
    class="preview-table"
    data-testid="preview-table"
  >
    <TruncatedNotice
      v-if="result.truncated"
      :rows="result.rowCount"
    />
    <el-table
      class="preview-table__table"
      :data="records"
      height="100%"
      border
      stripe
      size="small"
      empty-text="没有数据"
    >
      <el-table-column
        v-for="column in result.columns"
        :key="column.key"
        :prop="column.key"
        min-width="120"
        show-overflow-tooltip
      >
        <template #header>
          <div
            class="preview-table__header"
            data-testid="preview-header"
          >
            <span class="preview-table__name">{{ column.label }}</span>
            <span
              class="preview-table__type"
              data-testid="preview-header-type"
            >{{ DATA_TYPE_LABELS[column.dataType] }}</span>
          </div>
        </template>
        <template #default="{ row }">
          <span :class="{ 'preview-table__muted': muted(row[column.key], column) }">{{ cell(row[column.key], column) }}</span>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<style scoped>
.preview-table {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.preview-table__table {
  flex: 1;
  min-height: 0;
}

.preview-table__header {
  display: flex;
  flex-direction: column;
  line-height: 1.3;
}

.preview-table__type {
  font-size: 12px;
  font-weight: normal;
  color: var(--el-text-color-secondary);
}

.preview-table__muted {
  color: var(--el-text-color-placeholder);
}
</style>

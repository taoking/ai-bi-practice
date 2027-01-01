<script setup lang="ts">
// "查看 SQL" dialog (PRD US-94, CR-005 §4.4), shared by the chart editor, the chart view page and
// dashboard cards. Loading and errors are in `SqlDialogFrame`; reports have `ReportSqlDialog`.
// - Everything is rendered as text (no v-html). The SQL keeps its `?` and the bound values are
//   listed separately; there is deliberately no version with the values filled in (ADR-003).
// - A pivot table takes several statements (US-53): the finest level first, then one block per
//   subtotal and total level, in execution order.
import { computed } from 'vue'
import { ElAlert } from 'element-plus'
import type { DashboardChartSummary, DashboardFilter, GeneratedSql } from '../../api/types'
import { DATASOURCE_TYPE_LABELS } from '../../views/datasources/labels'
import SqlDialogFrame from './SqlDialogFrame.vue'
import SqlStatement from './SqlStatement.vue'
import { statementsOf } from './sqlStatements'

export interface ViewSqlRequest {
  chartName?: string
  load: (signal: AbortSignal) => Promise<GeneratedSql>
  /** The dashboard's saved filters, to name the ones in `ignoredFilterIds`. */
  filters?: readonly Pick<DashboardFilter, 'id' | 'name'>[]
  /** The dashboard's charts, to name the cross filter sources in `ignoredCrossFilterChartIds`. */
  charts?: readonly Pick<DashboardChartSummary, 'id' | 'name'>[]
}

const props = defineProps<{ request: ViewSqlRequest | null }>()
const emit = defineEmits<{ close: [] }>()

const frameRequest = computed(() => props.request && { name: props.request.chartName, load: props.request.load })

function ignoredFilterNames(result: GeneratedSql): string[] {
  const names = new Map((props.request?.filters ?? []).map((f) => [f.id, f.name]))
  return (result.ignoredFilterIds ?? []).map((id) => names.get(id) ?? id)
}

function ignoredCrossFilterNames(result: GeneratedSql): string[] {
  const names = new Map((props.request?.charts ?? []).map((c) => [c.id, c.name]))
  return (result.ignoredCrossFilterChartIds ?? []).map((id) => names.get(id) ?? `图表 #${id}`)
}
</script>

<template>
  <sql-dialog-frame
    v-slot="{ result }"
    :request="frameRequest"
    @close="emit('close')"
  >
    <p class="view-sql__hint">
      按当前配置生成，未执行，不是历史某次查询的语句。取值处为 <code>?</code>，实际绑定的值见下方参数列表。
    </p>

    <el-alert
      v-if="ignoredFilterNames(result).length > 0"
      type="info"
      :closable="false"
      show-icon
      :title="`这些筛选器不作用于本图表：${ignoredFilterNames(result).join('、')}`"
      data-test="view-sql-ignored-filters"
    />

    <el-alert
      v-if="ignoredCrossFilterNames(result).length > 0"
      type="info"
      :closable="false"
      show-icon
      :title="`这些图表上的联动选择不作用于本图表：${ignoredCrossFilterNames(result).join('、')}`"
      data-test="view-sql-ignored-cross-filters"
    />

    <p
      v-if="statementsOf(result).length > 1"
      class="view-sql__hint"
      data-test="view-sql-statement-count"
    >
      透视表取数要执行 {{ statementsOf(result).length }} 条语句：先列最细一级，其余按执行顺序排列。
    </p>

    <sql-statement
      v-for="(statement, i) in statementsOf(result)"
      :key="i"
      v-bind="statement"
    >
      <template
        v-if="i === 0"
        #meta
      >
        <div>
          <dt>数据库类型</dt>
          <dd data-test="view-sql-datasource-type">
            {{ DATASOURCE_TYPE_LABELS[result.datasourceType] }}
          </dd>
        </div>
        <div>
          <dt>数据源时区</dt>
          <dd data-test="view-sql-timezone">
            {{ result.timezone }}
          </dd>
        </div>
      </template>
    </sql-statement>
  </sql-dialog-frame>
</template>

<style scoped>
.view-sql__hint {
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
</style>

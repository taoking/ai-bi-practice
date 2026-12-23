<script setup lang="ts">
// "查看 SQL" dialog (PRD US-94, CR-005 §4.4), shared by the chart editor, the chart view page and
// dashboard cards. Open while `request` is set; every new request loads again.
// - Everything is rendered as text (no v-html). The SQL keeps its `?` and the bound values are
//   listed separately; there is deliberately no version with the values filled in (ADR-003).
// - A pivot table takes several statements (US-53): the finest level first, then one block per
//   subtotal and total level, in execution order.
// - Errors (an EDITOR's 403 on a SQL dataset, a deleted filter's 400, ...) are shown inside the dialog only.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElAlert, ElButton, ElDialog } from 'element-plus'
import { isAbortError, isApiError } from '../../api/errors'
import type { DashboardChartSummary, DashboardFilter, GeneratedSql } from '../../api/types'
import { DATASOURCE_TYPE_LABELS } from '../../views/datasources/labels'
import ErrorNotice from '../common/ErrorNotice.vue'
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

interface LoadError {
  message: string
  requestId?: string
  details: string[]
}

const result = shallowRef<GeneratedSql | null>(null)
const error = shallowRef<LoadError | null>(null)
/** Counts requests: a new one starts with new blocks, without the copy state of the previous. */
const requestNo = ref(0)
let controller: AbortController | null = null

const title = computed(() =>
  props.request?.chartName ? `查看 SQL · ${props.request.chartName}` : '查看 SQL',
)

const ignoredFilterNames = computed(() => {
  const names = new Map((props.request?.filters ?? []).map((f) => [f.id, f.name]))
  return (result.value?.ignoredFilterIds ?? []).map((id) => names.get(id) ?? id)
})

const ignoredCrossFilterNames = computed(() => {
  const names = new Map((props.request?.charts ?? []).map((c) => [c.id, c.name]))
  return (result.value?.ignoredCrossFilterChartIds ?? []).map((id) => names.get(id) ?? `图表 #${id}`)
})

const statements = computed(() => (result.value ? statementsOf(result.value) : []))

async function load(request: ViewSqlRequest): Promise<void> {
  const c = new AbortController()
  controller = c
  try {
    const data = await request.load(c.signal)
    if (controller === c) result.value = data
  } catch (e) {
    if (controller !== c || isAbortError(e)) return
    if (!isApiError(e)) {
      console.error('view SQL failed', e)
      error.value = { message: '获取 SQL 失败', details: [] }
    } else if (e.code === 'UNAUTHENTICATED') {
      // http.ts already sent the user to the login page.
      emit('close')
    } else {
      error.value = {
        message: e.message,
        requestId: e.requestId,
        details: e.fieldErrors.map((f) => f.message),
      }
    }
  }
}

function abort(): void {
  controller?.abort()
  controller = null
}

watch(
  () => props.request,
  (request) => {
    abort()
    result.value = null
    error.value = null
    requestNo.value++
    if (request) void load(request)
  },
  { immediate: true },
)

onBeforeUnmount(abort)

function onVisibleChange(visible: boolean): void {
  if (!visible) emit('close')
}
</script>

<template>
  <el-dialog
    :model-value="request !== null"
    :title="title"
    width="min(860px, 92vw)"
    top="6vh"
    append-to-body
    data-test="view-sql-dialog"
    @update:model-value="onVisibleChange"
  >
    <div
      v-if="error"
      class="view-sql__error"
      role="alert"
      data-test="view-sql-error"
    >
      <error-notice
        :message="error.message"
        :request-id="error.requestId"
      />
      <ul
        v-if="error.details.length > 0"
        class="view-sql__error-details"
      >
        <li
          v-for="(detail, i) in error.details"
          :key="i"
          data-test="view-sql-error-detail"
        >
          {{ detail }}
        </li>
      </ul>
    </div>

    <div
      v-else-if="result"
      class="view-sql"
      data-test="view-sql-content"
    >
      <p class="view-sql__hint">
        按当前配置生成，未执行，不是历史某次查询的语句。取值处为 <code>?</code>，实际绑定的值见下方参数列表。
      </p>

      <el-alert
        v-if="ignoredFilterNames.length > 0"
        type="info"
        :closable="false"
        show-icon
        :title="`这些筛选器不作用于本图表：${ignoredFilterNames.join('、')}`"
        data-test="view-sql-ignored-filters"
      />

      <el-alert
        v-if="ignoredCrossFilterNames.length > 0"
        type="info"
        :closable="false"
        show-icon
        :title="`这些图表上的联动选择不作用于本图表：${ignoredCrossFilterNames.join('、')}`"
        data-test="view-sql-ignored-cross-filters"
      />

      <p
        v-if="statements.length > 1"
        class="view-sql__hint"
        data-test="view-sql-statement-count"
      >
        透视表取数要执行 {{ statements.length }} 条语句：先列最细一级，其余按执行顺序排列。
      </p>

      <sql-statement
        v-for="(statement, i) in statements"
        :key="`${requestNo}-${i}`"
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
    </div>

    <p
      v-else
      class="view-sql__hint"
      data-test="view-sql-loading"
    >
      正在生成 SQL…
    </p>

    <template #footer>
      <el-button
        data-test="view-sql-close"
        @click="emit('close')"
      >
        关闭
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.view-sql {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.view-sql__hint {
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.view-sql__error {
  color: var(--el-color-danger);
}

.view-sql__error-details {
  margin: 8px 0 0;
  padding-left: 20px;
  font-size: 13px;
}
</style>

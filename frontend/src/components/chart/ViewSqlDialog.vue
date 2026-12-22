<script setup lang="ts">
// "查看 SQL" dialog (PRD US-94, CR-005 §4.4), shared by the chart editor, the chart view page and
// dashboard cards. Open while `request` is set; every new request loads again.
// - Everything is rendered as text (no v-html). The SQL keeps its `?` and the bound values are
//   listed separately; there is deliberately no version with the values filled in (ADR-003).
// - Errors (an EDITOR's 403 on a SQL dataset, a deleted filter's 400, ...) are shown inside the dialog only.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElAlert, ElButton, ElDialog } from 'element-plus'
import { isAbortError, isApiError } from '../../api/errors'
import type { DashboardFilter, GeneratedSql } from '../../api/types'
import { copyText } from '../../utils/clipboard'
import { DATA_TYPE_LABELS } from '../../utils/format'
import { DATASOURCE_TYPE_LABELS } from '../../views/datasources/labels'
import ErrorNotice from '../common/ErrorNotice.vue'

export interface ViewSqlRequest {
  chartName?: string
  load: (signal: AbortSignal) => Promise<GeneratedSql>
  /** The dashboard's saved filters, to name the ones in `ignoredFilterIds`. */
  filters?: readonly Pick<DashboardFilter, 'id' | 'name'>[]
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
const copyState = ref<'idle' | 'copied' | 'failed'>('idle')
let controller: AbortController | null = null

const title = computed(() =>
  props.request?.chartName ? `查看 SQL · ${props.request.chartName}` : '查看 SQL',
)

const ignoredFilterNames = computed(() => {
  const names = new Map((props.request?.filters ?? []).map((f) => [f.id, f.name]))
  return (result.value?.ignoredFilterIds ?? []).map((id) => names.get(id) ?? id)
})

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
    copyState.value = 'idle'
    if (request) void load(request)
  },
  { immediate: true },
)

onBeforeUnmount(abort)

async function copySql(): Promise<void> {
  const current = result.value
  if (!current) return
  const ok = await copyText(current.sql)
  if (result.value === current) copyState.value = ok ? 'copied' : 'failed'
}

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

      <dl class="view-sql__meta">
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
        <div>
          <dt>行数上限</dt>
          <dd data-test="view-sql-limit">
            {{ result.limit }}（SQL 里的 LIMIT 多 1，用来判断结果是否截断）
          </dd>
        </div>
        <div>
          <dt>SQL 指纹</dt>
          <dd data-test="view-sql-sha256">
            <code>{{ result.sqlSha256 }}</code>（不含参数值）
          </dd>
        </div>
      </dl>

      <section>
        <div class="view-sql__section-head">
          <h3>SQL</h3>
          <el-button
            size="small"
            data-test="view-sql-copy"
            @click="copySql"
          >
            {{ copyState === 'copied' ? '已复制' : copyState === 'failed' ? '复制失败，请手动选择' : '复制 SQL' }}
          </el-button>
        </div>
        <pre
          class="view-sql__code"
          tabindex="0"
          aria-label="SQL"
          data-test="view-sql-text"
        >{{ result.sql }}</pre>
      </section>

      <section>
        <div class="view-sql__section-head">
          <h3>参数（{{ result.params.length }}）</h3>
        </div>
        <p
          v-if="result.params.length === 0"
          class="view-sql__hint"
          data-test="view-sql-no-params"
        >
          没有参数
        </p>
        <div
          v-else
          class="view-sql__params"
          tabindex="0"
          role="region"
          aria-label="参数列表"
        >
          <table data-test="view-sql-params">
            <thead>
              <tr>
                <th scope="col">
                  序号
                </th>
                <th scope="col">
                  类型
                </th>
                <th scope="col">
                  值
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="param in result.params"
                :key="param.index"
                data-test="view-sql-param"
              >
                <td>{{ param.index }}</td>
                <td>{{ DATA_TYPE_LABELS[param.type] }}</td>
                <td>
                  <span
                    v-if="param.value === ''"
                    class="view-sql__empty"
                  >（空字符串）</span>
                  <code v-else>{{ param.value }}</code>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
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

.view-sql__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 24px;
  margin: 0;
  font-size: 13px;
}

.view-sql__meta > div {
  display: flex;
  gap: 8px;
}

.view-sql__meta dt {
  color: var(--el-text-color-secondary);
}

.view-sql__meta dd {
  margin: 0;
}

.view-sql__section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.view-sql__section-head h3 {
  margin: 0;
  font-size: 14px;
}

.view-sql__code {
  max-height: 36vh;
  margin: 0;
  padding: 10px 12px;
  overflow: auto;
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.view-sql__params {
  max-height: 24vh;
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.view-sql__params table {
  width: 100%;
  font-size: 13px;
  border-collapse: collapse;
}

.view-sql__params th,
.view-sql__params td {
  padding: 6px 12px;
  text-align: left;
  vertical-align: top;
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.view-sql__params th {
  position: sticky;
  top: 0;
  font-weight: 500;
  white-space: nowrap;
  color: var(--el-text-color-secondary);
  background: var(--el-bg-color);
}

.view-sql__params td:not(:last-child) {
  white-space: nowrap;
}

.view-sql__params td:last-child {
  width: 100%;
}

.view-sql__params code {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  background: var(--el-fill-color-light);
}

.view-sql__empty {
  color: var(--el-text-color-secondary);
}
</style>

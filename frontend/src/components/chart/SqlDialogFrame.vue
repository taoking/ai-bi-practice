<script setup lang="ts" generic="T">
// What every "查看 SQL" dialog has in common (PRD US-94): loading, errors and closing. The slot shows the result, as
// text only. Open while `request` is set; every new request loads again, an earlier answer is dropped.
// Errors (an EDITOR's 403 on a SQL dataset, a deleted filter's 400, ...) are shown inside the dialog only.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElButton, ElDialog } from 'element-plus'
import { isAbortError, isApiError, type ApiError } from '../../api/errors'
import ErrorNotice from '../common/ErrorNotice.vue'

export interface SqlRequest<R> {
  /** Name of the chart or report, for the title. */
  name?: string
  load: (signal: AbortSignal) => Promise<R>
  /** Lines below the message of an error; the field errors when left out. */
  errorDetails?: (error: ApiError) => string[]
}

const props = defineProps<{ request: SqlRequest<T> | null }>()
const emit = defineEmits<{ close: [] }>()
defineSlots<{ default(props: { result: T }): unknown }>()

interface LoadError {
  message: string
  requestId?: string
  details: string[]
}

const result = shallowRef<T | null>(null)
const error = shallowRef<LoadError | null>(null)
/** Counts requests: a new one starts with new content, without the copy state of the previous. */
const requestNo = ref(0)
let controller: AbortController | null = null

const title = computed(() => (props.request?.name ? `查看 SQL · ${props.request.name}` : '查看 SQL'))

async function load(request: SqlRequest<T>): Promise<void> {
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
        details: request.errorDetails ? request.errorDetails(e) : e.fieldErrors.map((f) => f.message),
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
      class="sql-dialog__error"
      role="alert"
      data-test="view-sql-error"
    >
      <error-notice
        :message="error.message"
        :request-id="error.requestId"
      />
      <ul
        v-if="error.details.length > 0"
        class="sql-dialog__error-details"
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
      :key="requestNo"
      class="sql-dialog__content"
      data-test="view-sql-content"
    >
      <slot :result="result" />
    </div>

    <p
      v-else
      class="sql-dialog__loading"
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
.sql-dialog__content {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.sql-dialog__loading {
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.sql-dialog__error {
  color: var(--el-color-danger);
}

.sql-dialog__error-details {
  margin: 8px 0 0;
  padding-left: 20px;
  font-size: 13px;
}
</style>

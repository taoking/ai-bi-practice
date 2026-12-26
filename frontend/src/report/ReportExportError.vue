<script setup lang="ts">
// Why an Excel export failed (PRD US-97, 架构 §3.7), above the result, which stays as it is.
import { computed } from 'vue'
import { ElAlert, ElButton } from 'element-plus'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import { NOT_GRANTED_NOTICE } from '../utils/datasourceAccess'
import type { ReportErrorKind, ReportViewError } from './renderError'

const props = defineProps<{
  error: ReportViewError
  /** Backend messages about parameters the page does not know: the report was changed in the meantime. */
  unknownParameterMessages: readonly string[]
}>()

const emit = defineEmits<{ retry: []; reload: []; close: [] }>()

const TITLES: Readonly<Record<ReportErrorKind, string>> = {
  'not-published': '报表已不再发布，不能导出',
  'not-granted': '没有数据源使用授权，不能导出',
  'not-found': '报表不存在，不能导出',
  invalid: '报表模板有错误，未能导出',
  'data-invalid': '报表数据异常，未能导出',
  'too-large': '报表超过上限，未能导出',
  busy: '系统繁忙，未能导出，请稍后重试',
  parameters: '参数有误，未能导出',
  general: '报表导出失败',
}
const WARNINGS: ReadonlySet<ReportErrorKind> = new Set([
  'not-published',
  'not-granted',
  'not-found',
  'too-large',
  'busy',
  'parameters',
])

const message = computed(() => {
  if (props.unknownParameterMessages.length > 0) return props.unknownParameterMessages.join('；')
  if (props.error.kind === 'not-granted') return NOT_GRANTED_NOTICE
  if (props.error.parameterErrors) return [...new Set(Object.values(props.error.parameterErrors))].join('；')
  return props.error.message
})
/** Left out when there is only one and it says the same as the message. */
const problems = computed(() => {
  const list = props.error.problems ?? []
  return list.length === 1 && list[0].message === props.error.message ? [] : list
})
</script>

<template>
  <el-alert
    :type="WARNINGS.has(error.kind) ? 'warning' : 'error'"
    show-icon
    :title="TITLES[error.kind]"
    :data-error-kind="error.kind"
    data-test="export-error"
    @close="emit('close')"
  >
    <error-notice
      :message="message"
      :request-id="error.requestId"
    />
    <p
      v-if="error.limitDetail"
      class="export-error__text"
      data-test="export-limit-detail"
    >
      {{ error.limitDetail }}
    </p>
    <ul
      v-if="problems.length > 0"
      class="export-error__text"
      data-test="export-problems"
    >
      <li
        v-for="(problem, idx) in problems"
        :key="`${problem.path}-${idx}`"
      >
        {{ problem.message }}
      </li>
    </ul>
    <el-button
      v-if="unknownParameterMessages.length > 0"
      class="export-error__action"
      size="small"
      type="primary"
      data-test="export-reload"
      @click="emit('reload')"
    >
      参数已变更，重新加载报表
    </el-button>
    <el-button
      v-else-if="error.retryable"
      class="export-error__action"
      size="small"
      type="primary"
      data-test="export-retry"
      @click="emit('retry')"
    >
      重试导出
    </el-button>
  </el-alert>
</template>

<style scoped>
.export-error__text {
  margin: 6px 0 0;
  font-size: 13px;
}

.export-error__action {
  margin-top: 10px;
}
</style>

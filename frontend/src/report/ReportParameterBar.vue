<script setup lang="ts">
// Parameter bar above a report result (PRD US-97, 架构 §3.7), on the view page and in the designer preview.
// Shows values and errors only; the state lives in useReportParameters.ts.
import { ElButton } from 'element-plus'
import type { FieldValues, ReportParameterSummary, ReportParameterValues } from '../api/types'
import type { ReportParameterValue } from './parameterValues'
import ReportParameterInput from './ReportParameterInput.vue'

const props = withDefaults(
  defineProps<{
    parameters: readonly ReportParameterSummary[]
    /** Value shown for each parameter, by ID (defaults included). */
    values: ReportParameterValues
    /** Shown under the controls when the prefilled relative dates may be off, see `useReportParameters`. */
    timeZoneNote?: string | null
    /** Message under a control, by parameter ID. */
    errors: Readonly<Record<string, string>>
    loadCandidates: (parameterId: string, q: string, signal: AbortSignal) => Promise<FieldValues>
    /** Says where the candidates of a parameter come from, see `ReportParameterInput`. */
    candidateKey?: (parameterId: string) => string
    /** Whether anything differs from the defaults, i.e. "恢复默认" has something to do. */
    changed: boolean
    /** The result below was made with other values. */
    stale: boolean
    loading: boolean
  }>(),
  { candidateKey: undefined, timeZoneNote: null },
)

const emit = defineEmits<{
  change: [parameterId: string, value: ReportParameterValue]
  query: []
  reset: []
}>()

function loaderOf(param: ReportParameterSummary) {
  if (!param.hasOptions) return undefined
  return (q: string, signal: AbortSignal) => props.loadCandidates(param.id, q, signal)
}
</script>

<template>
  <section
    v-if="parameters.length > 0"
    class="param-bar"
    data-test="report-parameter-bar"
  >
    <div class="param-bar__items">
      <div
        v-for="param in parameters"
        :key="param.id"
        class="param-bar__item"
        :data-parameter-id="param.id"
        data-test="report-parameter"
      >
        <span class="param-bar__label">
          <span
            v-if="param.required"
            class="param-bar__required"
            title="必填"
            data-test="param-required"
          >*</span>{{ param.name }}
        </span>
        <div class="param-bar__control">
          <report-parameter-input
            :type="param.type"
            :value-type="param.valueType"
            :value="values[param.id] ?? null"
            :label="param.name"
            :load-candidates="loaderOf(param)"
            :candidate-key="candidateKey?.(param.id)"
            @change="(v) => emit('change', param.id, v)"
          />
          <span
            v-if="errors[param.id]"
            class="param-bar__error"
            role="alert"
            data-test="param-error"
          >{{ errors[param.id] }}</span>
        </div>
      </div>
    </div>
    <div class="param-bar__actions">
      <span
        v-if="stale"
        class="param-bar__stale"
        data-test="param-stale"
      >
        参数已修改，点击「查询」更新结果
      </span>
      <el-button
        size="small"
        :disabled="!changed"
        data-test="param-reset"
        @click="emit('reset')"
      >
        恢复默认
      </el-button>
      <el-button
        type="primary"
        size="small"
        :loading="loading"
        data-test="param-query"
        @click="emit('query')"
      >
        查询
      </el-button>
    </div>
    <p
      v-if="timeZoneNote"
      class="param-bar__note"
      data-test="param-time-zone-note"
    >
      {{ timeZoneNote }}
    </p>
  </section>
</template>

<style scoped>
.param-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-bg-color);
}

.param-bar__items {
  display: flex;
  flex: 1;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 12px 18px;
  min-width: 0;
}

.param-bar__item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.param-bar__label {
  line-height: 24px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.param-bar__required {
  margin-right: 2px;
  color: var(--el-color-danger);
}

.param-bar__control {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.param-bar__error {
  max-width: 280px;
  font-size: 12px;
  line-height: 1.4;
  color: var(--el-color-danger);
}

.param-bar__actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.param-bar__actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.param-bar__note {
  flex-basis: 100%;
  margin: 0;
  font-size: 12px;
  color: var(--el-color-warning-dark-2);
}

.param-bar__stale {
  font-size: 12px;
  color: var(--el-color-warning-dark-2);
}
</style>

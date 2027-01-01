<script setup lang="ts">
// Inline preview panel for the report designer (PRD US-96, 架构 §3.7, #537).
// Renders `POST /api/reports/preview` results using the shared `ReportTable.vue` and displays
// result `notices`, loading/stale states, and in-place error guidance (`DATASOURCE_NOT_GRANTED`,
// `REPORT_TOO_LARGE`, `REPORT_DATA_INVALID`, `REPORT_INVALID`, `QUERY_BUSY`, general errors)
// with clickable cell location (`cellId` and `relatedCellId`). Never uses `v-html`.
import { computed } from 'vue'
import { ElAlert, ElButton, ElTag } from 'element-plus'
import type { ReportProblem, ReportResult, ReportTemplate } from '../api/types'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../components/common/NotGrantedNotice.vue'
import { formatDateTimeSeconds } from '../utils/format'
import { conditionPlaceText } from './conditionOps'
import { cellLabel, findCellById } from './gridModel'
import { analyzeTemplateParents } from './parents'
import { getDataInvalidReasonAdvice, getProblemAdvice } from './problemAdvice'
import type { ReportViewError } from './renderError'
import ReportTable from './ReportTable.vue'

const props = defineProps<{
  template: ReportTemplate
  loading: boolean
  result: ReportResult | null
  error: ReportViewError | null
  stale: boolean
  /** Required parameters are empty or a value has the wrong format, so there is nothing to preview yet. */
  parametersIncomplete?: boolean
}>()

const emit = defineEmits<{
  refresh: []
  cancel: []
  close: []
  /** `problem`: where in the cell it is. */
  'locate-cell': [cellId: string, problem?: ReportProblem]
}>()

const problems = computed<readonly ReportProblem[]>(() => props.error?.problems ?? [])

const parentAnalysis = computed(() => analyzeTemplateParents(props.template))
function adviceFor(problem: ReportProblem) {
  return getProblemAdvice(problem, props.template, parentAnalysis.value)
}

const dataInvalidAdvice = computed(() =>
  props.error?.dataInvalid ? getDataInvalidReasonAdvice(props.error.dataInvalid.reason) : null,
)

function coordOfCellId(cellId: string | undefined): string | null {
  if (!cellId) return null
  const cell = findCellById(props.template, cellId)
  return cell ? cellLabel(cell.row, cell.column) : null
}
</script>

<template>
  <section
    class="preview-panel"
    data-test="report-preview-panel"
  >
    <header class="preview-panel__head">
      <h2 class="preview-panel__title">
        预览结果
      </h2>
      <span
        v-if="result"
        class="preview-panel__time"
        data-test="preview-generated-at"
      >
        取数时间：{{ formatDateTimeSeconds(result.generatedAt) }}
      </span>
      <el-tag
        v-if="stale && result && !loading"
        size="small"
        type="warning"
        data-test="preview-stale-tag"
      >
        模板已修改，请重新预览
      </el-tag>
      <span class="preview-panel__spacer" />
      <el-button
        v-if="loading"
        size="small"
        data-test="preview-cancel"
        @click="emit('cancel')"
      >
        取消预览
      </el-button>
      <el-button
        v-else
        size="small"
        data-test="preview-refresh"
        @click="emit('refresh')"
      >
        重新预览
      </el-button>
      <el-button
        size="small"
        link
        data-test="preview-close"
        @click="emit('close')"
      >
        收起
      </el-button>
    </header>

    <!-- Parameter bar (#565). -->
    <slot name="parameters" />

    <p
      v-if="loading && !result && !error"
      class="preview-panel__loading"
      data-test="preview-loading"
    >
      正在生成预览…
    </p>

    <div
      v-else-if="error"
      class="preview-panel__error"
      :data-error-kind="error.kind"
      data-test="preview-error"
    >
      <not-granted-notice
        v-if="error.kind === 'not-granted'"
        data-test="preview-not-granted"
      >
        <p class="preview-panel__text">
          没有数据源使用授权，未能预览报表。当前草稿已保留在页面上。
        </p>
      </not-granted-notice>

      <el-alert
        v-else-if="error.kind === 'too-large'"
        type="warning"
        :closable="false"
        show-icon
        title="报表结果或模板超过上限，未能生成预览"
      >
        <error-notice
          :message="error.message"
          :request-id="error.requestId"
        />
        <p
          v-if="error.limitDetail"
          class="preview-panel__text"
          data-test="preview-limit-detail"
        >
          {{ error.limitDetail }}
        </p>
      </el-alert>

      <el-alert
        v-else-if="error.kind === 'parameters'"
        type="warning"
        :closable="false"
        show-icon
        title="参数有误，未能生成预览"
      >
        <error-notice
          message="请按参数栏里的提示修改后重新查询。"
          :request-id="error.requestId"
        />
      </el-alert>

      <el-alert
        v-else-if="error.kind === 'busy'"
        type="warning"
        :closable="false"
        show-icon
        title="系统繁忙，请稍后重试"
      >
        <error-notice
          :message="error.message"
          :request-id="error.requestId"
        />
        <div class="preview-panel__actions">
          <el-button
            size="small"
            type="primary"
            data-test="preview-retry"
            @click="emit('refresh')"
          >
            重试
          </el-button>
        </div>
      </el-alert>

      <el-alert
        v-else-if="error.kind === 'data-invalid'"
        type="error"
        :closable="false"
        show-icon
        title="报表数据异常，未能生成预览"
      >
        <error-notice
          :message="error.message"
          :request-id="error.requestId"
        />
        <div
          v-if="dataInvalidAdvice"
          class="preview-panel__advice"
          data-test="preview-data-invalid-advice"
        >
          <span class="preview-panel__reason-tag">{{ dataInvalidAdvice.label }}</span>
          <span>{{ dataInvalidAdvice.advice }}</span>
          <el-button
            v-if="error.dataInvalid?.cellId && coordOfCellId(error.dataInvalid.cellId)"
            link
            type="danger"
            size="small"
            data-test="preview-data-locate"
            @click="emit('locate-cell', error.dataInvalid!.cellId!)"
          >
            定位格子 {{ coordOfCellId(error.dataInvalid.cellId) }}
          </el-button>
        </div>
      </el-alert>

      <el-alert
        v-else-if="error.kind === 'invalid'"
        type="error"
        :closable="false"
        show-icon
        title="报表模板有错误，未能生成预览"
      >
        <error-notice
          :message="error.message"
          :request-id="error.requestId"
        />
        <ul
          v-if="problems.length > 0"
          class="preview-panel__problems"
          data-test="preview-problems"
        >
          <li
            v-for="(problem, idx) in problems"
            :key="`${problem.path}-${idx}`"
            class="preview-panel__problem-item"
            data-test="preview-problem-item"
          >
            <div class="preview-panel__problem-main">
              <span class="preview-panel__reason-tag">
                {{ adviceFor(problem).label }}
              </span>
              <span>{{ problem.message }}</span>
              <el-button
                v-if="problem.cellId && coordOfCellId(problem.cellId)"
                link
                type="danger"
                size="small"
                data-test="preview-problem-locate"
                @click="emit('locate-cell', problem.cellId!, problem)"
              >
                定位 {{ coordOfCellId(problem.cellId) }}{{ conditionPlaceText(problem) }}
              </el-button>
              <el-button
                v-if="problem.relatedCellId && coordOfCellId(problem.relatedCellId)"
                link
                type="warning"
                size="small"
                data-test="preview-problem-locate-related"
                @click="emit('locate-cell', problem.relatedCellId!)"
              >
                关联格 {{ coordOfCellId(problem.relatedCellId) }}
              </el-button>
            </div>
            <p
              class="preview-panel__problem-advice"
              data-test="preview-problem-advice"
            >
              改法建议：{{ adviceFor(problem).advice }}
            </p>
          </li>
        </ul>
      </el-alert>

      <el-alert
        v-else
        type="error"
        :closable="false"
        show-icon
        title="报表预览失败"
      >
        <error-notice
          :message="error.message"
          :request-id="error.requestId"
        />
        <div
          v-if="error.retryable"
          class="preview-panel__actions"
        >
          <el-button
            size="small"
            type="primary"
            data-test="preview-retry"
            @click="emit('refresh')"
          >
            重试
          </el-button>
        </div>
      </el-alert>
    </div>

    <div
      v-else-if="result"
      class="preview-panel__body"
    >
      <div
        v-if="result.notices.length > 0"
        class="preview-panel__notices"
        data-test="preview-notices"
      >
        <el-alert
          v-for="(notice, idx) in result.notices"
          :key="idx"
          type="warning"
          :closable="false"
          show-icon
          :title="notice.message"
          data-test="preview-notice"
        />
      </div>

      <div class="preview-panel__table-wrap">
        <report-table :result="result" />
        <div
          v-if="loading"
          class="preview-panel__refreshing"
          data-test="preview-refreshing"
        >
          正在更新预览…
        </div>
      </div>
    </div>

    <p
      v-else
      class="preview-panel__empty"
      data-test="preview-empty"
    >
      <template v-if="parametersIncomplete">
        请先填好上面的参数，再点击「查询」。
      </template>
      <template v-else>
        暂无预览结果，请点击「重新预览」生成当前模板的报表结果。
      </template>
    </p>
  </section>
</template>

<style scoped>
.preview-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.preview-panel__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}

.preview-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}

.preview-panel__time {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.preview-panel__spacer {
  flex: 1;
}

.preview-panel__loading,
.preview-panel__empty {
  margin: 0;
  padding: 16px 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.preview-panel__text {
  margin: 6px 0 0;
  font-size: 13px;
}

.preview-panel__actions {
  margin-top: 8px;
}

.preview-panel__advice {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 6px;
  font-size: 13px;
  line-height: 1.5;
}

.preview-panel__problems {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 8px 0 0;
  padding-left: 18px;
  font-size: 13px;
}

.preview-panel__problem-main {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.preview-panel__reason-tag {
  display: inline-block;
  padding: 0 6px;
  border-radius: 3px;
  background: var(--el-color-danger-light-8);
  color: var(--el-color-danger);
  font-size: 12px;
  font-weight: 500;
}

.preview-panel__problem-advice {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.preview-panel__notices {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 8px;
}

.preview-panel__table-wrap {
  position: relative;
  max-height: 460px;
  overflow: auto;
}

.preview-panel__refreshing {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgb(255 255 255 / 65%);
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
</style>

<script setup lang="ts">
import { onBeforeUnmount, shallowRef } from 'vue'
import { ElButton } from 'element-plus'
import { exportChart } from '../../api/endpoints/charts'
import { exportDashboardChart } from '../../api/endpoints/dashboards'
import { isAbortError, isApiError, type ApiError } from '../../api/errors'
import type { DashboardChartDataRequest, Id } from '../../api/types'
import { saveBlob, toSafeFilename } from '../../utils/download'
import { isResourceNotVisible } from '../../utils/visibility'
import ErrorNotice from '../common/ErrorNotice.vue'

const props = defineProps<{
  chartId: Id
  dashboardId?: Id
  request?: DashboardChartDataRequest
}>()

/** The user may not see the chart any more; the error is shown here as well, in case nobody listens. */
const emit = defineEmits<{ 'not-visible': [error: ApiError] }>()

const pending = shallowRef<AbortController | null>(null)
const error = shallowRef<{ message: string; requestId?: string } | null>(null)

onBeforeUnmount(() => pending.value?.abort())

async function download(): Promise<void> {
  const { chartId, dashboardId, request } = props
  if (pending.value || (dashboardId !== undefined && !request)) return
  const controller = new AbortController()
  pending.value = controller
  error.value = null
  try {
    const file = dashboardId === undefined
      ? await exportChart(chartId, controller.signal)
      : await exportDashboardChart(dashboardId, chartId, request!, controller.signal)
    if (!controller.signal.aborted) saveBlob(file.blob, toSafeFilename(file.filename ?? '', '.xlsx', '图表'))
  } catch (e) {
    if (controller.signal.aborted || isAbortError(e)) return
    if (isApiError(e)) {
      if (e.code !== 'UNAUTHENTICATED') error.value = { message: `导出失败：${e.message}`, requestId: e.requestId }
      if (isResourceNotVisible(e)) emit('not-visible', e)
    } else {
      error.value = { message: '导出失败，请重试' }
    }
  } finally {
    pending.value = null
  }
}
</script>

<template>
  <el-button
    :link="dashboardId !== undefined"
    size="small"
    :loading="!!pending"
    :disabled="!!pending || (dashboardId !== undefined && !request)"
    :data-test="dashboardId === undefined ? 'export' : `card-export-${chartId}`"
    @click="download"
  >
    导出 Excel
  </el-button>
  <error-notice
    v-if="error"
    class="chart-export-error"
    role="alert"
    data-test="export-error"
    :message="error.message"
    :request-id="error.requestId"
  />
</template>

<style scoped>
.chart-export-error {
  order: 1;
  flex-basis: 100%;
  color: var(--el-color-danger);
  font-size: 12px;
  overflow-wrap: anywhere;
}
</style>

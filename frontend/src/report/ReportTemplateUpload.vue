<script setup lang="ts">
// "上传表样" of the designer (#678, 架构 §2.15.16): choose an Excel file, have the backend read it, and ask when the
// canvas has something to lose. It never changes the template itself: `replace` hands over what was read. What is lost is
// that of the template at that moment, not at the time of the upload. Closing it aborts the request.
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { ElAlert, ElButton, ElDialog } from 'element-plus'
import { importReportTemplate } from '../api/endpoints/reports'
import { isAbortError, isApiError } from '../api/errors'
import type { ReportTemplate, ReportTemplateImport } from '../api/types'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import { canvasLosses, importFileProblem } from './templateImport'

const props = defineProps<{ template: ReportTemplate }>()
const emit = defineEmits<{ replace: [imported: ReportTemplateImport]; close: [] }>()

const input = ref<HTMLInputElement | null>(null)
const confirmButton = ref<InstanceType<typeof ElButton> | null>(null)
const fileName = ref('')
const uploading = ref(false)
const error = ref<{ message: string; requestId?: string } | null>(null)
/** Read, waiting for the answer. */
const imported = shallowRef<ReportTemplateImport | null>(null)
const losses = computed(() => canvasLosses(props.template))
let controller: AbortController | null = null

function onFileChange(): void {
  const file = input.value?.files?.[0]
  if (!file) return
  void upload(file)
  input.value!.value = '' // the same file can be chosen again, corrected
}

async function upload(file: File): Promise<void> {
  if (uploading.value) return
  imported.value = null
  fileName.value = file.name
  const problem = importFileProblem(file)
  error.value = problem === null ? null : { message: problem }
  if (problem !== null) return

  const c = new AbortController()
  controller = c
  uploading.value = true
  try {
    const result = await importReportTemplate(file, c.signal)
    if (c.signal.aborted) return
    if (losses.value.length === 0) {
      emit('replace', result)
      return
    }
    imported.value = result
    await nextTick()
    confirmButton.value?.ref?.focus()
  } catch (e) {
    if (c.signal.aborted || isAbortError(e)) return
    if (!isApiError(e)) error.value = { message: '上传失败' }
    // `http.ts` is on the way to the login page already.
    else if (e.code !== 'UNAUTHENTICATED') error.value = { message: e.message, requestId: e.requestId }
  } finally {
    if (controller === c) uploading.value = false
  }
}

onBeforeUnmount(() => controller?.abort())
</script>

<template>
  <el-dialog
    :model-value="true"
    title="上传表样"
    width="min(560px, 94vw)"
    append-to-body
    :close-on-click-modal="false"
    data-test="upload-dialog"
    @close="emit('close')"
  >
    <div class="upload">
      <template v-if="imported">
        <p data-test="upload-question">
          要用「{{ fileName }}」（{{ imported.rowCount }} 行 × {{ imported.columnCount }} 列）替换整个画布吗？现在的这些内容会丢掉：
        </p>
        <ul data-test="upload-losses">
          <li
            v-for="loss in losses"
            :key="loss"
          >
            {{ loss }}
          </li>
        </ul>
        <p class="upload__hint">
          数据来源和它们的筛选、参数、纸张、方向和边距都保留。替换后可以撤销。
        </p>
      </template>
      <template v-else>
        <p>读取 Excel 文件里第一张可见的工作表，用它的文字、合并、样式和列宽替换整个画布，再在设计页绑定数据。</p>
        <p class="upload__hint">
          只支持 .xlsx，最多 1 MB，图片也算在内。公式、图片和隐藏的行列不会导入。
        </p>
      </template>
      <p
        v-if="uploading"
        role="status"
        data-test="upload-progress"
      >
        正在读取「{{ fileName }}」…
      </p>
      <el-alert
        v-if="error"
        type="error"
        show-icon
        :closable="false"
        :title="`没有导入「${fileName}」，画布没有变`"
        data-test="upload-error"
      >
        <error-notice
          :message="error.message"
          :request-id="error.requestId"
        />
      </el-alert>
      <input
        ref="input"
        type="file"
        accept=".xlsx"
        hidden
        aria-label="选择 Excel 文件"
        data-test="upload-file"
        @change="onFileChange"
      >
    </div>
    <template #footer>
      <el-button
        data-test="upload-cancel"
        @click="emit('close')"
      >
        取消
      </el-button>
      <el-button
        :type="imported ? 'default' : 'primary'"
        :loading="uploading"
        data-test="upload-choose"
        @click="input?.click()"
      >
        {{ imported || error ? '重新选择文件' : '选择文件' }}
      </el-button>
      <el-button
        v-if="imported"
        ref="confirmButton"
        type="primary"
        data-test="upload-confirm"
        @click="emit('replace', imported)"
      >
        替换画布
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.upload {
  display: flex;
  flex-direction: column;
  gap: 10px;
  overflow-wrap: anywhere;
}

.upload p,
.upload ul {
  margin: 0;
}

.upload ul {
  padding-left: 18px;
  line-height: 1.6;
}

.upload__hint {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
</style>

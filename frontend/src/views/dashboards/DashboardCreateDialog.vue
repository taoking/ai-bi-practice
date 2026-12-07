<script setup lang="ts">
// Create-dashboard dialog opened from DashboardListView (PRD US-60).
// Creates an empty dashboard and emits `created` so the caller opens `/dashboards/:id?mode=edit`.
import { reactive, ref, watch } from 'vue'
import { ElButton, ElDialog, ElForm, ElFormItem, ElInput, type FormInstance, type FormRules } from 'element-plus'
import { createDashboard } from '../../api/endpoints/dashboards'
import type { Dashboard } from '../../api/types'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { handleApiError } from '../../utils/handleError'
import {
  checkDescription,
  checkName,
  DESCRIPTION_MAX,
  formValidator,
  NAME_MAX,
} from '../datasources/validation'

const props = defineProps<{ visible: boolean }>()

const emit = defineEmits<{
  created: [dashboard: Dashboard]
  close: []
}>()

const FORM_FIELDS = ['name', 'description'] as const
const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(FORM_FIELDS)

const formRef = ref<FormInstance>()
const form = reactive({ name: '', description: '' })
const submitting = ref(false)

const rules: FormRules = {
  name: [{ validator: formValidator(checkName), trigger: 'blur' }],
  description: [{ validator: formValidator((v: string) => checkDescription(v.trim())), trigger: 'blur' }],
}

watch(
  () => props.visible,
  (open) => {
    if (!open) return
    form.name = ''
    form.description = ''
    clearFieldErrors()
    formRef.value?.clearValidate()
  },
)

watch([() => form.name, () => form.description], () => clearFieldErrors())

async function submit(): Promise<void> {
  if (submitting.value) return
  clearFieldErrors()
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  const name = form.name.trim()
  const description = form.description.trim()
  submitting.value = true
  try {
    const created = await createDashboard({
      name,
      ...(description === '' ? {} : { description }),
      layout: [],
      filters: [],
    })
    emit('created', created)
  } catch (e) {
    handleApiError(e, { onFieldErrors })
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="新建仪表盘"
    width="480px"
    :close-on-click-modal="false"
    destroy-on-close
    data-test="dashboard-create-dialog"
    @close="emit('close')"
  >
    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-width="72px"
      @submit.prevent="submit"
    >
      <el-form-item
        label="名称"
        prop="name"
        :error="fieldErrors.name"
      >
        <el-input
          v-model="form.name"
          :maxlength="NAME_MAX"
          placeholder="输入仪表盘名称"
          data-test="dashboard-name-input"
        />
      </el-form-item>
      <el-form-item
        label="描述"
        prop="description"
        :error="fieldErrors.description"
      >
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="3"
          :maxlength="DESCRIPTION_MAX"
          placeholder="描述（可选）"
          data-test="dashboard-description-input"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button
        data-test="dashboard-create-cancel"
        @click="emit('close')"
      >
        取消
      </el-button>
      <el-button
        type="primary"
        :loading="submitting"
        :disabled="submitting"
        data-test="dashboard-create-submit"
        @click="submit"
      >
        创建并编辑
      </el-button>
    </template>
  </el-dialog>
</template>

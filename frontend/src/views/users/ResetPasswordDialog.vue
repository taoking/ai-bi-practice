<script setup lang="ts">
// Reset a user's password (PRD US-05). The backend ends all of that user's sessions; for
// one's own account the next request is a 401 and the app goes to the login page.
import { computed, reactive, ref } from 'vue'
import {
  ElAlert,
  ElButton,
  ElDialog,
  ElForm,
  ElFormItem,
  ElInput,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import { resetUserPassword } from '../../api/endpoints/users'
import type { User } from '../../api/types'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { useAuthStore } from '../../stores/auth'
import { handleUserError } from './userErrors'
import { checkPassword, formValidator } from './validation'

const props = defineProps<{ user: Pick<User, 'id' | 'username' | 'displayName'> }>()

const emit = defineEmits<{ done: [user: User]; close: [] }>()

const auth = useAuthStore()
interface ResetPasswordForm {
  newPassword: string
  confirm: string
}

/** Fields shown under an el-form-item; backend errors on others become a toast. */
const FORM_FIELDS = ['newPassword'] as const satisfies readonly (keyof ResetPasswordForm)[]
const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(FORM_FIELDS)
const isSelf = computed(() => props.user.id === auth.user?.id)

const formRef = ref<FormInstance>()
const form = reactive<ResetPasswordForm>({ newPassword: '', confirm: '' })
const rules: FormRules = {
  newPassword: [{ validator: formValidator(checkPassword), trigger: 'blur' }],
  confirm: [
    {
      validator: formValidator((v) => (v === form.newPassword ? null : '两次输入的密码不一致')),
      trigger: 'blur',
    },
  ],
}
const submitting = ref(false)

async function submit(): Promise<void> {
  if (submitting.value) return
  clearFieldErrors()
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    emit('done', await resetUserPassword(props.user.id, { newPassword: form.newPassword }))
  } catch (e) {
    handleUserError(e, { onFieldErrors })
  } finally {
    submitting.value = false
  }
}

function onVisibleChange(visible: boolean): void {
  if (!visible) emit('close')
}
</script>

<template>
  <el-dialog
    :model-value="true"
    :title="`重置密码：${user.displayName}（${user.username}）`"
    width="480px"
    append-to-body
    :close-on-click-modal="false"
    data-test="reset-password-dialog"
    @update:model-value="onVisibleChange"
  >
    <el-alert
      :title="isSelf ? '这是你自己的账号：重置后你需要用新密码重新登录。' : '重置后该用户的所有会话立即失效，需要用新密码重新登录。'"
      type="warning"
      :closable="false"
      show-icon
      class="reset-password__alert"
    />
    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-width="80px"
      @submit.prevent="submit"
    >
      <el-form-item
        label="新密码"
        prop="newPassword"
        :error="fieldErrors.newPassword"
      >
        <el-input
          v-model="form.newPassword"
          name="newPassword"
          type="password"
          autocomplete="new-password"
          show-password
          placeholder="8～64 个字符，含字母和数字"
        />
      </el-form-item>
      <el-form-item
        label="确认密码"
        prop="confirm"
      >
        <el-input
          v-model="form.confirm"
          name="confirm"
          type="password"
          autocomplete="new-password"
          show-password
        />
      </el-form-item>
      <button
        type="submit"
        hidden
      />
    </el-form>
    <template #footer>
      <el-button @click="emit('close')">
        取消
      </el-button>
      <el-button
        type="primary"
        :loading="submitting"
        data-test="reset-password-submit"
        @click="submit"
      >
        重置密码
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.reset-password__alert {
  margin-bottom: 16px;
}
</style>

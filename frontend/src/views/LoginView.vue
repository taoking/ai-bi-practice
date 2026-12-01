<script setup lang="ts">
// Login page (US-02, PRD §2.1, §2.12). The guard sends logged-in users away before this renders.
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElButton, ElCard, ElForm, ElFormItem, ElInput, type FormInstance, type FormRules } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { useFieldErrors } from '../composables/useFieldErrors'
import { handleApiError } from '../utils/handleError'
import { safeRedirect } from '../utils/redirect'

// Same limits as LoginRequest in openapi.yaml.
const USERNAME_MAX = 32
const PASSWORD_MAX = 64

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
interface LoginForm {
  username: string
  password: string
}

/** Fields shown under an el-form-item; backend errors on others become a toast. */
const FORM_FIELDS = ['username', 'password'] as const satisfies readonly (keyof LoginForm)[]
const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(FORM_FIELDS)

const formRef = ref<FormInstance>()
const form = reactive<LoginForm>({ username: '', password: '' })
const rules: FormRules = {
  username: [
    { required: true, whitespace: true, message: '请输入用户名', trigger: 'blur' },
    { max: USERNAME_MAX, message: `用户名不超过 ${USERNAME_MAX} 个字符`, trigger: 'blur' },
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { max: PASSWORD_MAX, message: `密码不超过 ${PASSWORD_MAX} 个字符`, trigger: 'blur' },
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
    await auth.login(form.username.trim(), form.password)
    // PRD §2.1: only an in-app path is followed; anything else goes home.
    await router.replace(safeRedirect(route.query.redirect))
  } catch (e) {
    handleApiError(e, { onFieldErrors })
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <main class="login-view">
    <el-card class="login-view__card">
      <h1 class="login-view__title">
        BI 系统
      </h1>
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        @submit.prevent="submit"
      >
        <el-form-item
          label="用户名"
          prop="username"
          :error="fieldErrors.username"
        >
          <el-input
            v-model="form.username"
            name="username"
            autocomplete="username"
            :maxlength="USERNAME_MAX"
          />
        </el-form-item>
        <el-form-item
          label="密码"
          prop="password"
          :error="fieldErrors.password"
        >
          <el-input
            v-model="form.password"
            name="password"
            type="password"
            autocomplete="current-password"
            show-password
            :maxlength="PASSWORD_MAX"
          />
        </el-form-item>
        <el-button
          class="login-view__submit"
          type="primary"
          native-type="submit"
          :loading="submitting"
        >
          登录
        </el-button>
      </el-form>
    </el-card>
  </main>
</template>

<style scoped>
.login-view {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100%;
  background: var(--el-bg-color-page);
}

.login-view__card {
  width: 360px;
}

.login-view__title {
  margin: 0 0 24px;
  font-size: 22px;
  text-align: center;
}

.login-view__submit {
  width: 100%;
}
</style>

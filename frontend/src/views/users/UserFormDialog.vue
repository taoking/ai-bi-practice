<script setup lang="ts">
// Create / edit a user (PRD US-05). Edit reads the detail first and sends back its `version`
// (PRD §2.7); a 409 `VERSION_CONFLICT` opens the conflict dialog, whose "重新加载" re-reads
// the detail into this form. The username cannot change after creation; an admin cannot
// change its own role (the backend says SELF_OPERATION, the form does not offer it).
import { computed, reactive, ref } from 'vue'
import {
  ElButton,
  ElDialog,
  ElForm,
  ElFormItem,
  ElInput,
  ElLoading,
  ElRadio,
  ElRadioGroup,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import { createUser, getUser, updateUser } from '../../api/endpoints/users'
import { isApiError } from '../../api/errors'
import type { Id, Role, User } from '../../api/types'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { ROLE_LABELS, useAuthStore } from '../../stores/auth'
import { handleUserError } from './userErrors'
import {
  USERNAME_MAX,
  checkDisplayName,
  checkPassword,
  checkUsername,
  formValidator,
} from './validation'

const props = withDefaults(defineProps<{ userId?: Id }>(), { userId: undefined })

const emit = defineEmits<{
  saved: [user: User]
  close: []
  /** The list should reload (after "重新加载" in the conflict dialog). */
  refresh: []
}>()

const vLoading = ElLoading.directive
const auth = useAuthStore()
interface UserForm {
  username: string
  displayName: string
  role: Role
  password: string
}

/** Fields shown under an el-form-item; backend errors on others become a toast. */
const FORM_FIELDS = [
  'username',
  'displayName',
  'role',
  'password',
] as const satisfies readonly (keyof UserForm)[]
const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(FORM_FIELDS)

const isEdit = computed(() => props.userId !== undefined)
const isSelf = computed(() => isEdit.value && props.userId === auth.user?.id)
const roles = Object.keys(ROLE_LABELS) as Role[]

const formRef = ref<FormInstance>()
const form = reactive<UserForm>({ username: '', displayName: '', role: 'VIEWER', password: '' })
let version: number | undefined

const rules = computed<FormRules>(() => ({
  username: isEdit.value ? [] : [{ validator: formValidator(checkUsername), trigger: 'blur' }],
  displayName: [{ validator: formValidator(checkDisplayName), trigger: 'blur' }],
  role: [{ required: true, message: '请选择角色', trigger: 'change' }],
  password: isEdit.value ? [] : [{ validator: formValidator(checkPassword), trigger: 'blur' }],
}))

const loading = ref(false)
const submitting = ref(false)

async function load(): Promise<void> {
  if (props.userId === undefined) return
  loading.value = true
  try {
    const user = await getUser(props.userId)
    form.username = user.username
    form.displayName = user.displayName
    form.role = user.role
    version = user.version
    clearFieldErrors()
    formRef.value?.clearValidate()
  } catch (e) {
    handleUserError(e)
    emit('close')
  } finally {
    loading.value = false
  }
}

// PRD §2.7 "重新加载（放弃我的修改）": the latest detail replaces what was typed.
useConflictReload(async () => {
  emit('refresh')
  await load()
})

void load()

async function submit(): Promise<void> {
  if (submitting.value || loading.value) return
  clearFieldErrors()
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    const displayName = form.displayName.trim()
    const saved =
      props.userId !== undefined && version !== undefined
        ? await updateUser(props.userId, { displayName, role: form.role, version })
        : await createUser({ username: form.username, displayName, role: form.role, password: form.password })
    emit('saved', saved)
  } catch (e) {
    if (isApiError(e) && e.code === 'DUPLICATE_NAME') {
      // Only the username is unique among user fields (PRD §2.8).
      fieldErrors.value = { username: e.message }
      return
    }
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
    :title="isEdit ? '编辑用户' : '新建用户'"
    width="480px"
    append-to-body
    :close-on-click-modal="false"
    data-test="user-form-dialog"
    @update:model-value="onVisibleChange"
  >
    <el-form
      ref="formRef"
      v-loading="loading"
      :model="form"
      :rules="rules"
      label-width="80px"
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
          autocomplete="off"
          :maxlength="USERNAME_MAX"
          :disabled="isEdit"
          placeholder="3～32 位字母、数字、_ . -"
        />
      </el-form-item>
      <el-form-item
        label="显示名"
        prop="displayName"
        :error="fieldErrors.displayName"
      >
        <el-input
          v-model="form.displayName"
          name="displayName"
          autocomplete="off"
        />
      </el-form-item>
      <el-form-item
        label="角色"
        prop="role"
        :error="fieldErrors.role"
      >
        <el-radio-group
          v-model="form.role"
          :disabled="isSelf"
          data-test="role-select"
        >
          <el-radio
            v-for="r in roles"
            :key="r"
            :value="r"
            :data-test="`role-${r}`"
          >
            {{ ROLE_LABELS[r] }}
          </el-radio>
        </el-radio-group>
        <div
          v-if="isSelf"
          class="user-form__hint"
          data-test="self-role-hint"
        >
          不能修改自己的角色
        </div>
      </el-form-item>
      <el-form-item
        v-if="!isEdit"
        label="初始密码"
        prop="password"
        :error="fieldErrors.password"
      >
        <el-input
          v-model="form.password"
          name="password"
          type="password"
          autocomplete="new-password"
          show-password
          placeholder="8～64 个字符，含字母和数字"
        />
      </el-form-item>
      <!-- Lets Enter submit the form. -->
      <button
        type="submit"
        hidden
      />
    </el-form>
    <template #footer>
      <el-button
        data-test="user-form-cancel"
        @click="emit('close')"
      >
        取消
      </el-button>
      <el-button
        type="primary"
        :loading="submitting"
        :disabled="loading"
        data-test="user-form-submit"
        @click="submit"
      >
        保存
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.user-form__hint {
  width: 100%;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.5;
}
</style>

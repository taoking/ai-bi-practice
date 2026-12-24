<script setup lang="ts">
// Create / edit a datasource (PRD US-10, US-11, US-12; ADMIN only, the route guard checks).
// - "测试连接" tests what is in the form; when editing, an empty password means the stored one,
//   unless the connection target changed: then the password must be typed again (US-10, #73).
// - The backend re-tests on save. Its 422 DATASOURCE_* answers show in the same result area.
// - WRITABLE / UNKNOWN: save needs "我已了解风险，仍然保存"; SUPERUSER: use another account.
//   Any change to the connection fields drops the result and the acknowledgement (US-12).
// - Edit sends back the `version` read (PRD §2.7); 409 opens the conflict dialog.
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  ElAlert,
  ElButton,
  ElForm,
  ElFormItem,
  ElInput,
  ElInputNumber,
  ElLoading,
  ElMessage,
  ElRadio,
  ElRadioGroup,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import {
  createDatasource,
  getDatasource,
  testDatasourceConnection,
  updateDatasource,
} from '../../api/endpoints/datasources'
import { isApiError } from '../../api/errors'
import type { Datasource, DatasourceType, Id, RequestBody } from '../../api/types'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { CONNECTION_TARGET_ADVICE, CONNECTION_TARGET_NOTICE } from '../../utils/datasourceAccess'
import { formatDateTime } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import ConnectionCheckResult from './ConnectionCheckResult.vue'
import { fromSaveError, fromTestResult, type ConnectionCheck } from './connectionCheck'
import {
  DATASOURCE_TYPES,
  defaultPort,
  needsRiskAcknowledgement,
  privilegeSummary,
} from './labels'
import {
  DB_IDENTIFIER_MAX,
  DESCRIPTION_MAX,
  HOST_MAX,
  NAME_MAX,
  PASSWORD_MAX,
  PORT_MAX,
  PORT_MIN,
  PASSWORD_REENTRY_MESSAGE,
  TIMEZONE_MAX,
  checkDatabase,
  checkDescription,
  checkHost,
  checkName,
  checkPassword,
  checkPort,
  checkTimezone,
  checkUsername,
  formValidator,
  type PasswordRule,
} from './validation'

const props = withDefaults(defineProps<{ datasourceId?: Id }>(), { datasourceId: undefined })

const LIST_ROUTE = { name: 'datasources' } as const
/** What "测试连接" validates and sends; changing any of them drops the last result. */
const CONNECTION_FIELDS = [
  'type',
  'host',
  'port',
  'database',
  'username',
  'password',
] as const satisfies readonly (keyof FormState)[]
/** Fields shown under an el-form-item; backend errors on others become a toast. */
const FORM_FIELDS = [
  ...CONNECTION_FIELDS,
  'name',
  'timezone',
  'description',
] as const satisfies readonly (keyof FormState)[]

const vLoading = ElLoading.directive
const router = useRouter()
const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(FORM_FIELDS)

const isEdit = computed(() => props.datasourceId !== undefined)

interface FormState {
  name: string
  type: DatasourceType
  host: string
  port: number | undefined
  database: string
  username: string
  password: string
  timezone: string
  description: string
}

function emptyForm(): FormState {
  return {
    name: '',
    type: 'POSTGRESQL',
    host: '',
    port: defaultPort('POSTGRESQL'),
    database: '',
    username: '',
    password: '',
    timezone: 'UTC',
    description: '',
  }
}

const formRef = ref<FormInstance>()
const form = reactive<FormState>(emptyForm())
/** The detail as read (edit only): source of `version` and of "did the connection change". */
const current = shallowRef<Datasource | null>(null)

const loading = ref(false)
const testing = ref(false)
const submitting = ref(false)
const check = shallowRef<ConnectionCheck | null>(null)
const acknowledged = ref(false)

let testController: AbortController | null = null

/** Drops the shown result, its acknowledgement and any test still running. */
function resetCheck(): void {
  testController?.abort()
  testController = null
  testing.value = false
  check.value = null
  acknowledged.value = false
}

/**
 * Edit only: the form points at another database than the stored detail (type, host, port or
 * database differs). The grants and published content would follow there, so the page says so
 * (#522). Compared as is, like the backend (no case folding or trimming); the port by its
 * effective value.
 */
const databaseChanged = computed(() => {
  const ds = current.value
  if (!isEdit.value || !ds) return false
  return (
    form.type !== ds.type ||
    form.host !== ds.host ||
    (form.port ?? defaultPort(form.type)) !== ds.port ||
    form.database !== ds.database
  )
})

/**
 * Edit only: another database or another account than the stored detail. Then the stored
 * password is not reused and must be typed again (US-10, US-11, #73).
 */
const targetChanged = computed(
  () => databaseChanged.value || (isEdit.value && current.value !== null && form.username !== current.value.username),
)

const passwordRule = computed<PasswordRule>(() => {
  if (!isEdit.value) return 'required'
  return targetChanged.value ? 'reentry' : 'optional'
})

const passwordPlaceholder = computed(() => {
  if (passwordRule.value === 'reentry') return PASSWORD_REENTRY_MESSAGE
  return passwordRule.value === 'optional' ? '已设置，留空则不修改' : ''
})

/** Create, or an edit that touches host, port, database, username or password (US-10, US-12). */
const connectionChanged = computed(() => {
  const ds = current.value
  if (!isEdit.value || !ds) return true
  return targetChanged.value || form.password !== ''
})

const level = computed(() => (check.value?.kind === 'connected' ? check.value.privilege.level : null))
/** Saving will be re-checked and the account is risky: the box must be ticked first. */
const ackRequired = computed(() => connectionChanged.value && level.value !== null && needsRiskAcknowledgement(level.value))
const superuserBlocked = computed(() => connectionChanged.value && level.value === 'SUPERUSER')
/**
 * Edit without connection changes, and the test found a risky account (WRITABLE, UNKNOWN,
 * SUPERUSER): the result says "不能接入" / "有写权限" yet saving is allowed, because the backend
 * does not redo the read-only check when only name, description or time zone change (US-10,
 * openapi updateDatasource; a MySQL time zone is still checked, but that is not this check).
 */
const noRecheckNote = computed(
  () => isEdit.value && !connectionChanged.value && level.value !== null && level.value !== 'READ_ONLY',
)

const saveBlockedHint = computed(() => {
  if (superuserBlocked.value) return '请改用只读账号后再保存'
  if (ackRequired.value && !acknowledged.value) return '勾选「我已了解风险，仍然保存」后才能保存'
  return ''
})

// US-12: a result (and its acknowledgement) only holds for the connection it was made with.
watch(() => CONNECTION_FIELDS.map((f) => form[f]), resetCheck)

// Back to the stored target: an empty password is fine again, so drop the "re-enter" error.
watch(targetChanged, (changed) => {
  if (changed) return
  formRef.value?.clearValidate('password')
  if (fieldErrors.value.password !== undefined) fieldErrors.value = { ...fieldErrors.value, password: undefined }
})

// The default port follows the type, unless the user typed another one. Create only: the
// type is fixed when editing, and loading a detail must not touch its port.
watch(
  () => form.type,
  (type, previous) => {
    if (isEdit.value) return
    if (form.port === undefined || form.port === defaultPort(previous)) form.port = defaultPort(type)
  },
)

const timezones = (() => {
  const supported = (Intl as { supportedValuesOf?: (key: 'timeZone') => string[] }).supportedValuesOf
  const names = supported ? supported('timeZone') : []
  return ['UTC', ...names.filter((n) => n !== 'UTC')]
})()

const rules = computed<FormRules<FormState>>(() => ({
  name: [{ validator: formValidator(checkName), trigger: 'blur' }],
  type: [{ required: true, message: '请选择类型', trigger: 'change' }],
  host: [{ validator: formValidator(checkHost), trigger: 'blur' }],
  port: [{ validator: formValidator(checkPort), trigger: 'blur' }],
  database: [{ validator: formValidator(checkDatabase), trigger: 'blur' }],
  username: [{ validator: formValidator(checkUsername), trigger: 'blur' }],
  password: [
    { validator: formValidator((v: string) => checkPassword(v, passwordRule.value)), trigger: 'blur' },
  ],
  timezone: [{ validator: formValidator(checkTimezone), trigger: 'blur' }],
  description: [{ validator: formValidator(checkDescription), trigger: 'blur' }],
}))

async function load(): Promise<void> {
  resetCheck()
  clearFieldErrors()
  if (props.datasourceId === undefined) {
    current.value = null
    Object.assign(form, emptyForm())
    return
  }
  loading.value = true
  try {
    const ds = await getDatasource(props.datasourceId)
    current.value = ds
    Object.assign(form, {
      name: ds.name,
      type: ds.type,
      host: ds.host,
      port: ds.port,
      database: ds.database,
      username: ds.username,
      password: '',
      timezone: ds.timezone,
      description: ds.description ?? '',
    })
    formRef.value?.clearValidate()
  } catch (e) {
    handleApiError(e)
    void router.push(LIST_ROUTE)
  } finally {
    loading.value = false
  }
}

watch(() => props.datasourceId, load, { immediate: true })

// PRD §2.7 "重新加载（放弃我的修改）": the latest detail replaces what was typed.
useConflictReload(load)

onBeforeUnmount(() => testController?.abort())

async function validFields(fields: readonly string[]): Promise<boolean> {
  const f = formRef.value
  if (!f) return false
  return f.validateField([...fields]).then(
    () => true,
    () => false,
  )
}

function connectionRequest(): RequestBody<'testDatasourceConnection'> {
  const body: RequestBody<'testDatasourceConnection'> = {
    type: form.type,
    host: form.host,
    port: form.port,
    database: form.database,
    username: form.username,
    timezone: form.timezone,
  }
  if (form.password !== '') body.password = form.password
  if (props.datasourceId !== undefined) body.datasourceId = props.datasourceId
  return body
}

async function testConnection(): Promise<void> {
  if (testing.value || loading.value) return
  clearFieldErrors()
  if (!(await validFields(CONNECTION_FIELDS))) return
  resetCheck()
  const controller = new AbortController()
  testController = controller
  testing.value = true
  try {
    const result = await testDatasourceConnection(connectionRequest(), controller.signal)
    if (controller.signal.aborted) return
    check.value = fromTestResult(result)
  } catch (e) {
    if (controller.signal.aborted) return
    handleApiError(e, { onFieldErrors })
  } finally {
    if (testController === controller) {
      testController = null
      testing.value = false
    }
  }
}

async function save(): Promise<Datasource> {
  const name = form.name.trim()
  const description = form.description.trim()
  const port = form.port ?? defaultPort(form.type)
  const ds = current.value
  if (props.datasourceId !== undefined && ds) {
    const body: RequestBody<'updateDatasource'> = {
      name,
      type: form.type,
      host: form.host,
      port,
      database: form.database,
      username: form.username,
      timezone: form.timezone,
      description: description === '' ? null : description,
      acknowledgeWriteRisk: acknowledged.value,
      version: ds.version,
    }
    if (form.password !== '') body.password = form.password
    return updateDatasource(props.datasourceId, body)
  }
  const body: RequestBody<'createDatasource'> = {
    name,
    type: form.type,
    host: form.host,
    port,
    database: form.database,
    username: form.username,
    password: form.password,
    timezone: form.timezone,
    acknowledgeWriteRisk: acknowledged.value,
  }
  if (description !== '') body.description = description
  return createDatasource(body)
}

async function submit(): Promise<void> {
  if (submitting.value || loading.value || saveBlockedHint.value) return
  clearFieldErrors()
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    const saved = await save()
    ElMessage.success(isEdit.value ? `已保存「${saved.name}」` : `已新建数据源「${saved.name}」`)
    void router.push(LIST_ROUTE)
  } catch (e) {
    const fromSave = fromSaveError(e)
    if (fromSave) {
      check.value = fromSave
      acknowledged.value = false
      return
    }
    if (isApiError(e) && e.code === 'DUPLICATE_NAME') {
      // Only the name is unique among datasource fields (PRD §2.8).
      fieldErrors.value = { name: e.message }
      return
    }
    handleApiError(e, { onFieldErrors })
  } finally {
    submitting.value = false
  }
}

function cancel(): void {
  void router.push(LIST_ROUTE)
}
</script>

<template>
  <section class="datasource-form-view">
    <h2 class="datasource-form-view__title">
      {{ isEdit ? '编辑数据源' : '新建数据源' }}
    </h2>
    <el-form
      ref="formRef"
      v-loading="loading"
      class="datasource-form-view__form"
      :model="form"
      :rules="rules"
      label-width="96px"
      data-test="datasource-form"
      @submit.prevent="submit"
    >
      <el-form-item
        label="名称"
        prop="name"
        :error="fieldErrors.name"
      >
        <el-input
          v-model="form.name"
          name="name"
          autocomplete="off"
          :maxlength="NAME_MAX"
        />
      </el-form-item>
      <el-form-item
        label="类型"
        prop="type"
        :error="fieldErrors.type"
      >
        <el-radio-group
          v-model="form.type"
          :disabled="isEdit"
          data-test="type-select"
        >
          <el-radio
            v-for="t in DATASOURCE_TYPES"
            :key="t.value"
            :value="t.value"
            :disabled="isEdit || t.unavailable !== undefined"
            :data-test="`type-${t.value}`"
          >
            {{ t.label }}{{ t.unavailable ? `（${t.unavailable}）` : '' }}
          </el-radio>
        </el-radio-group>
        <div
          v-if="isEdit"
          class="datasource-form-view__hint"
          data-test="type-immutable-hint"
        >
          类型创建后不能修改
        </div>
      </el-form-item>
      <el-form-item
        label="主机"
        prop="host"
        :error="fieldErrors.host"
      >
        <el-input
          v-model="form.host"
          name="host"
          autocomplete="off"
          :maxlength="HOST_MAX"
          placeholder="主机名或 IPv4"
        />
      </el-form-item>
      <el-form-item
        label="端口"
        prop="port"
        :error="fieldErrors.port"
      >
        <el-input-number
          v-model="form.port"
          name="port"
          :min="PORT_MIN"
          :max="PORT_MAX"
          :step="1"
          step-strictly
          :controls="false"
          data-test="port"
        />
      </el-form-item>
      <el-form-item
        label="数据库名"
        prop="database"
        :error="fieldErrors.database"
      >
        <el-input
          v-model="form.database"
          name="database"
          autocomplete="off"
          :maxlength="DB_IDENTIFIER_MAX"
        />
      </el-form-item>
      <el-alert
        v-if="databaseChanged"
        class="datasource-form-view__target-notice"
        type="warning"
        :closable="false"
        show-icon
        :title="CONNECTION_TARGET_NOTICE"
        :description="CONNECTION_TARGET_ADVICE"
        data-test="connection-target-notice"
      />
      <el-form-item
        label="用户名"
        prop="username"
        :error="fieldErrors.username"
      >
        <el-input
          v-model="form.username"
          name="username"
          autocomplete="off"
          :maxlength="DB_IDENTIFIER_MAX"
          placeholder="建议使用只读账号"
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
          autocomplete="new-password"
          show-password
          :maxlength="PASSWORD_MAX"
          :placeholder="passwordPlaceholder"
        />
      </el-form-item>
      <el-form-item
        label="时区"
        prop="timezone"
        :error="fieldErrors.timezone"
      >
        <!-- A native datalist: ~600 suggestions, still free text (the backend knows Java's names). -->
        <el-input
          v-model.trim="form.timezone"
          name="timezone"
          autocomplete="off"
          list="datasource-timezones"
          :maxlength="TIMEZONE_MAX"
          class="datasource-form-view__timezone"
        />
        <datalist id="datasource-timezones">
          <option
            v-for="tz in timezones"
            :key="tz"
            :value="tz"
          />
        </datalist>
        <div class="datasource-form-view__hint">
          数据库里不带时区的时间按此时区理解
        </div>
      </el-form-item>
      <el-form-item
        label="描述"
        prop="description"
        :error="fieldErrors.description"
      >
        <el-input
          v-model="form.description"
          name="description"
          type="textarea"
          :rows="3"
          :maxlength="DESCRIPTION_MAX"
          show-word-limit
        />
      </el-form-item>

      <el-form-item
        v-if="current"
        label="当前检查"
      >
        <span data-test="current-privilege">
          {{ privilegeSummary(current) }}（{{ formatDateTime(current.privilege.checkedAt) }} 检查）
        </span>
      </el-form-item>

      <el-form-item v-if="check">
        <connection-check-result
          v-model:acknowledged="acknowledged"
          :check="check"
          :ack-required="ackRequired"
        />
        <div
          v-if="noRecheckNote"
          class="datasource-form-view__hint datasource-form-view__note"
          data-test="no-recheck-note"
        >
          未修改连接信息，保存时不会重新做只读检测（只改名称、描述、时区时沿用原检查结果）。要换账号，请修改用户名和密码。
        </div>
      </el-form-item>

      <el-form-item>
        <el-button
          :loading="testing"
          :disabled="loading"
          data-test="test-connection"
          @click="testConnection"
        >
          测试连接
        </el-button>
        <el-button
          type="primary"
          :loading="submitting"
          :disabled="loading || saveBlockedHint !== ''"
          data-test="datasource-submit"
          @click="submit"
        >
          保存
        </el-button>
        <el-button
          data-test="datasource-cancel"
          @click="cancel"
        >
          取消
        </el-button>
        <span
          v-if="saveBlockedHint"
          class="datasource-form-view__hint datasource-form-view__blocked"
          data-test="save-blocked-hint"
        >
          {{ saveBlockedHint }}
        </span>
      </el-form-item>
      <!-- Lets Enter submit the form. -->
      <button
        type="submit"
        hidden
      />
    </el-form>
  </section>
</template>

<style scoped>
.datasource-form-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.datasource-form-view__form {
  max-width: 640px;
}

.datasource-form-view__timezone {
  width: 240px;
}

.datasource-form-view__hint {
  width: 100%;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.5;
}

.datasource-form-view__target-notice {
  margin-bottom: 18px;
}

.datasource-form-view__note {
  margin-top: 8px;
}

.datasource-form-view__blocked {
  width: auto;
  margin-left: 12px;
}
</style>
